package dev.mirutime.tester

import dev.mirutime.core.host.CaptureStep
import dev.mirutime.core.host.CapturedRequest
import dev.mirutime.core.host.WebviewCaptureOptions
import dev.mirutime.core.host.WebviewCaptureResult
import dev.mirutime.core.host.WebviewFetcher
import dev.mirutime.core.host.WebviewScripts
import dev.mirutime.core.media.MediaSniffer
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

// Hidden-page lane for the JVM tester: shells out to wv_capture.py (python +
// DrissionPage + Brave), the same shape CfSolver uses for Cloudflare. The lib
// owns when to call the seam (NetworkBindings); this class only turns the call
// into a browser run and back into the core's result types.
//
// Script resolution: $WV_CAPTURE_SCRIPT, then ./wv_capture.py in the working
// directory (gradle run uses this project's root). The interpreter mirrors
// CfSolver: $WV_CAPTURE_PYTHON, then ./.cf-venv/bin/python, then python3.
class TesterWebviewFetcher(
    private val script: File = resolveScript(),
    private val timeoutSeconds: Long = PROCESS_TIMEOUT_SECONDS,
) : WebviewFetcher {

    // fetch is capture without the request list: only the HTML is read.
    override suspend fun fetch(
        url: String,
        click: String?,
        expect: String?,
        timeoutMs: Long,
    ): String? = capture(
        url,
        WebviewCaptureOptions(clickSelector = click, expect = expect, capture = false),
        timeoutMs,
    )?.html

    override suspend fun capture(
        url: String,
        options: WebviewCaptureOptions,
        timeoutMs: Long,
    ): WebviewCaptureResult? {
        if (!script.isFile) {
            System.err.println("[WV] capture script not found: ${script.absolutePath}")
            return null
        }
        // options.manual is deliberately ignored: the hidden lane has no window
        // to show (Platform parity with the Android implementation).
        val payload = buildJsonObject {
            put("click", options.clickSelector)
            if (options.clickSelectors.isNotEmpty()) {
                put(
                    "clicks",
                    kotlinx.serialization.json.JsonArray(
                        options.clickSelectors.map { JsonPrimitive(it) },
                    ),
                )
            }
            put("waitFor", options.waitForSelector)
            put("settleMs", options.settleMs)
            put("expect", options.expect)
            put("probe", options.probe)
            put("capture", options.capture)
            put("timeoutMs", timeoutMs)
            put("headers", JsonObject(options.headers.mapValues { JsonPrimitive(it.value) }))
            // The page scripts live in the lib: ship the real probe instead of
            // keeping a copy in the Python script.
            if (options.probe) put("probeJs", WebviewScripts.PROBE)
        }.toString()

        val output = runCatching { runCapture(url, payload) }.getOrElse { e ->
            System.err.println("[WV] capture failed for ${truncate(url)}: ${e.message}")
            return null
        }
        return runCatching { parse(output) }.getOrElse { e ->
            System.err.println("[WV] bad capture output for ${truncate(url)}: ${e.message}")
            null
        }
    }

    // stdout goes to a temp file, not a pipe: the captured HTML easily exceeds
    // the pipe buffer, and readText() before waitFor() would make the process
    // timeout unenforceable. stderr is INHERITED (DrissionPage is chatty).
    private fun runCapture(url: String, payload: String): String {
        val out = File.createTempFile("wv_capture", ".json")
        try {
            val process = ProcessBuilder(pythonBin(), script.absolutePath, url, payload)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .redirectOutput(out)
                .start()
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw IllegalStateException("browser run exceeded ${timeoutSeconds}s")
            }
            if (process.exitValue() != 0) {
                throw IllegalStateException("python exited with code ${process.exitValue()}")
            }
            return out.readText()
        } finally {
            out.delete()
        }
    }

    private fun parse(stdout: String): WebviewCaptureResult {
        val root = CAPTURE_JSON.parseToJsonElement(stdout).jsonObject
        val requests = parseRequests(root["requests"])
        val steps = runCatching { root["steps"]?.jsonArray }.getOrNull().orEmpty().map { element ->
            val stepRequests = parseRequests(runCatching { element.jsonObject["requests"] }.getOrNull())
            CaptureStep(requests = stepRequests, media = MediaSniffer.sniff(stepRequests))
        }
        return WebviewCaptureResult(
            html = root.text("html"),
            finalUrl = root.text("finalUrl"),
            requests = requests,
            media = MediaSniffer.sniff(requests),
            cookies = null,
            localStorage = root["localStorage"].stringMap(),
            probeJson = root.text("probeJson"),
            steps = steps,
        )
    }

    private fun parseRequests(element: JsonElement?): List<CapturedRequest> =
        runCatching { element?.jsonArray }.getOrNull().orEmpty().mapNotNull { item ->
            val obj = runCatching { item.jsonObject }.getOrNull() ?: return@mapNotNull null
            val requestUrl = obj.text("url") ?: return@mapNotNull null
            val headers = obj["headers"].stringMap()
            CapturedRequest(
                url = requestUrl,
                method = obj.text("method") ?: "GET",
                resourceType = normalizeType(obj.text("resourceType") ?: typeFromAccept(headers)),
                isMainFrame = obj.bool("isMainFrame"),
                headers = headers,
            )
        }

    private fun pythonBin(): String {
        System.getenv("WV_CAPTURE_PYTHON")?.takeIf { it.isNotBlank() }?.let { return it }
        val venv = File(System.getProperty("user.dir"), ".cf-venv/bin/python")
        if (venv.isFile) return venv.absolutePath
        return "python3"
    }

    private fun JsonElement.text(key: String): String? =
        runCatching { jsonObject[key]?.jsonPrimitive?.content }.getOrNull()

    private fun JsonElement.bool(key: String): Boolean =
        runCatching { jsonObject[key]?.jsonPrimitive?.content == "true" }.getOrDefault(false)

    private fun JsonElement?.stringMap(): Map<String, String> =
        runCatching {
            this?.jsonObject.orEmpty().mapValues { (_, value) -> value.jsonPrimitive.content }
        }.getOrDefault(emptyMap())

    // The app emits document/xhr/image/css/other (WebviewCaptureRecorder);
    // the tester must use the same vocabulary or plugin branches and
    // EmbedProbe's xhr filter behave differently under DrissionPage.
    private fun normalizeType(raw: String?): String = when (raw?.lowercase()) {
        "document" -> "document"
        "xhr", "fetch", "eventsource" -> "xhr"
        "stylesheet", "css" -> "css"
        "image" -> "image"
        else -> "other"
    }

    // CDP reports the resource type; a request that never got a response type
    // is classified from its Accept header (the Android side sees the same
    // header in shouldInterceptRequest).
    private fun typeFromAccept(headers: Map<String, String>): String {
        val accept = headers.entries
            .firstOrNull { it.key.equals("accept", ignoreCase = true) }
            ?.value?.lowercase()
            ?: return "other"
        return when {
            "text/html" in accept -> "document"
            "json" in accept || "javascript" in accept -> "xhr"
            "image/" in accept -> "image"
            "text/css" in accept -> "css"
            else -> "other"
        }
    }

    private fun truncate(url: String): String =
        if (url.length > 100) url.take(100) + "..." else url

    companion object {
        // One browser run: launch + load + settle + quit. 60s keeps a hung
        // page from pinning the tester past the bridge timeout.
        private const val PROCESS_TIMEOUT_SECONDS = 60L

        private val CAPTURE_JSON = Json { ignoreUnknownKeys = true }

        private fun resolveScript(): File {
            val explicit = System.getenv("WV_CAPTURE_SCRIPT")?.takeIf { it.isNotBlank() }
            if (explicit != null) return File(explicit)
            return File(System.getProperty("user.dir"), "wv_capture.py")
        }
    }
}
