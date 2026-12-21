package com.dafeiyu.photodirector.director

import android.util.Base64
import com.dafeiyu.photodirector.guidance.NormalizedBox
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

interface CloudPreviewTransport {
    fun submit(request: CloudPreviewRequest, subjectFile: File, sceneFile: File): CloudPreviewResponse
}

/**
 * Plug-and-play HTTP transport for the future cloud GPU preview service:
 * - Reads endpoint URL (and optional `BEARER=<token>` on line 2) from
 *   `files/preview_assets/cloud_endpoint.txt`.
 * - Always exports `files/preview_assets/latest_cloud_request.json` matching C's exact schema.
 * - When no endpoint is configured, returns honest [CloudPreviewStatus.UNCONFIGURED] with zero fake output.
 * - When configured, POSTs contract + base64 subject/scene JPEGs and validates the returned contract.
 */
class CloudPreviewHttpTransport(
    private val assetsDir: File,
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 60_000,
) : CloudPreviewTransport {

    data class EndpointConfig(
        val url: String,
        val bearerToken: String? = null,
    )

    fun endpointFile(): File = File(assetsDir, ENDPOINT_FILE_NAME)

    fun latestContractFile(): File = File(assetsDir, LATEST_REQUEST_FILE_NAME)

    fun readEndpointConfig(): EndpointConfig? {
        val file = endpointFile()
        if (!file.isFile || !file.canRead()) return null
        val lines = runCatching { file.readLines() }.getOrNull().orEmpty()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        val url = lines.firstOrNull() ?: return null
        if (!url.startsWith("http://") && !url.startsWith("https://")) return null
        val bearer = lines.drop(1).firstOrNull { it.startsWith("BEARER=", ignoreCase = true) }
            ?.substringAfter('=')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return EndpointConfig(url = url, bearerToken = bearer)
    }

    override fun submit(
        request: CloudPreviewRequest,
        subjectFile: File,
        sceneFile: File,
    ): CloudPreviewResponse {
        assetsDir.mkdirs()
        runCatching { latestContractFile().writeText(request.toContractJson()) }

        val config = readEndpointConfig()
            ?: return CloudPreviewResponse(
                requestId = request.requestId,
                requestRevision = request.requestRevision,
                status = CloudPreviewStatus.UNCONFIGURED,
                inputVersionsFingerprint = request.inputVersionsFingerprint,
                failureReason = "cloud_endpoint_not_configured (${endpointFile().name})",
            )

        if (!subjectFile.isFile || !sceneFile.isFile) {
            return CloudPreviewResponse(
                requestId = request.requestId,
                requestRevision = request.requestRevision,
                status = CloudPreviewStatus.FAILED,
                inputVersionsFingerprint = request.inputVersionsFingerprint,
                failureClass = "OTHER",
                failureReason = "local_asset_file_missing",
            )
        }

        val uploadStartNs = System.nanoTime()
        var conn: HttpURLConnection? = null
        return try {
            val subjectB64 = Base64.encodeToString(subjectFile.readBytes(), Base64.NO_WRAP)
            val sceneB64 = Base64.encodeToString(sceneFile.readBytes(), Base64.NO_WRAP)
            val envelope = buildString(subjectB64.length + sceneB64.length + 1024) {
                append('{')
                append("\"contract\":").append(request.toContractJson())
                append(",\"appearance_image_base64\":\"").append(subjectB64).append('"')
                append(",\"scene_image_base64\":\"").append(sceneB64).append('"')
                append('}')
            }.toByteArray(Charsets.UTF_8)

            conn = (URL(config.url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                if (!config.bearerToken.isNullOrBlank()) {
                    setRequestProperty("Authorization", "Bearer ${config.bearerToken}")
                }
            }
            conn.outputStream.use { it.write(envelope) }
            val uploadMs = ((System.nanoTime() - uploadStartNs) / 1_000_000L).coerceAtLeast(1L)

            val httpCode = conn.responseCode
            val dlStartNs = System.nanoTime()
            val stream = if (httpCode in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { readAllUtf8(it) }.orEmpty()
            if (httpCode !in 200..299) {
                return CloudPreviewResponse(
                    requestId = request.requestId,
                    requestRevision = request.requestRevision,
                    status = CloudPreviewStatus.FAILED,
                    inputVersionsFingerprint = request.inputVersionsFingerprint,
                    stageMs = mapOf("upload_ms" to uploadMs),
                    failureClass = "OTHER",
                    failureReason = "http_$httpCode: ${body.take(160)}",
                )
            }
            val parsed = parseServerResponse(request, body, uploadMs, dlStartNs, config.bearerToken)
            parsed
        } catch (t: SocketTimeoutException) {
            CloudPreviewResponse(
                requestId = request.requestId,
                requestRevision = request.requestRevision,
                status = CloudPreviewStatus.TIMEOUT,
                inputVersionsFingerprint = request.inputVersionsFingerprint,
                failureClass = "OTHER",
                failureReason = "socket_timeout:${t.message ?: "timeout"}",
            )
        } catch (t: Throwable) {
            CloudPreviewResponse(
                requestId = request.requestId,
                requestRevision = request.requestRevision,
                status = CloudPreviewStatus.FAILED,
                inputVersionsFingerprint = request.inputVersionsFingerprint,
                failureClass = "OTHER",
                failureReason = "${t.javaClass.simpleName}:${t.message ?: "error"}",
            )
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun parseServerResponse(
        request: CloudPreviewRequest,
        body: String,
        uploadMs: Long,
        dlStartNs: Long,
        bearerToken: String?,
    ): CloudPreviewResponse {
        val json = JSONObject(body)
        val respReqId = json.optString("request_id", request.requestId)
        val respRev = json.optInt("request_revision", request.requestRevision)
        val statusStr = json.optString("status", "FAILED").uppercase()
        val status = runCatching { CloudPreviewStatus.valueOf(statusStr) }
            .getOrDefault(CloudPreviewStatus.FAILED)

        val fingerprint = extractFingerprint(json)
            ?: return CloudPreviewResponse(
                requestId = respReqId,
                requestRevision = respRev,
                status = CloudPreviewStatus.FAILED,
                inputVersionsFingerprint = "missing_input_versions",
                failureClass = "OTHER",
                failureReason = "server_omitted_input_versions",
            )

        val stageMs = LinkedHashMap<String, Long>()
        stageMs["upload_ms"] = uploadMs
        json.optJSONObject("stage_ms")?.let { stages ->
            for (key in listOf("queue_ms", "infer_ms")) {
                if (stages.has(key)) stageMs[key] = stages.optLong(key, 0L)
            }
        }

        if (status != CloudPreviewStatus.SUCCEEDED) {
            stageMs["download_ms"] = ((System.nanoTime() - dlStartNs) / 1_000_000L).coerceAtLeast(1L)
            return CloudPreviewResponse(
                requestId = respReqId,
                requestRevision = respRev,
                status = status,
                inputVersionsFingerprint = fingerprint,
                modelId = json.optString("model_id", ""),
                weightsVersion = json.optString("weights_version", ""),
                stageMs = stageMs,
                failureClass = json.optString("failure_class", "OTHER").ifBlank { "OTHER" },
                failureReason = json.optString("failure_reason", statusStr),
            )
        }

        val outputAssetId = json.optString("output_asset_id", "").ifBlank { null }
        val outputBytes: ByteArray? = when {
            json.has("output_image_base64") && !json.isNull("output_image_base64") ->
                Base64.decode(json.getString("output_image_base64"), Base64.DEFAULT)
            json.has("output_url") && !json.isNull("output_url") ->
                downloadBytes(json.getString("output_url"), bearerToken)
            else -> null
        }
        val downloadMs = ((System.nanoTime() - dlStartNs) / 1_000_000L).coerceAtLeast(1L)
        stageMs["download_ms"] = downloadMs

        if (outputBytes == null || outputBytes.isEmpty()) {
            return CloudPreviewResponse(
                requestId = respReqId,
                requestRevision = respRev,
                status = CloudPreviewStatus.FAILED,
                inputVersionsFingerprint = fingerprint,
                stageMs = stageMs,
                failureClass = "OTHER",
                failureReason = "missing_output_image_payload",
            )
        }
        val safeAsset = (outputAssetId ?: "out").replace(Regex("[^A-Za-z0-9._-]"), "_")
        val outFile = File(assetsDir, "preview_r${respRev}_${safeAsset}.jpg")
        outFile.writeBytes(outputBytes)

        return CloudPreviewResponse(
            requestId = respReqId,
            requestRevision = respRev,
            status = CloudPreviewStatus.SUCCEEDED,
            inputVersionsFingerprint = fingerprint,
            modelId = json.optString("model_id", ""),
            weightsVersion = json.optString("weights_version", ""),
            outputAssetId = outputAssetId,
            outputLocalPath = outFile.absolutePath,
            outputExpiresInS = json.optInt("output_expires_in_s", 0).takeIf { it > 0 },
            stageMs = stageMs,
        )
    }

    private fun extractFingerprint(json: JSONObject): String? {
        val direct = json.optString("input_versions_fingerprint", "")
        if (direct.isNotBlank()) return direct
        val iv = json.optJSONObject("input_versions") ?: return null
        val tb = iv.optJSONArray("target_box") ?: return null
        if (tb.length() != 4) return null
        val box = runCatching {
            NormalizedBox(tb.getDouble(0), tb.getDouble(1), tb.getDouble(2), tb.getDouble(3))
        }.getOrNull() ?: return null
        return CloudPreviewRequest.buildFingerprint(
            appearanceAssetId = iv.optString("appearance_asset_id", ""),
            sceneAssetId = iv.optString("scene_asset_id", ""),
            cameraRevision = iv.optString("camera_revision", ""),
            targetBox = box,
            poseTemplateId = iv.optString("pose_template_id", ""),
            poseTemplateVersion = iv.optString("pose_template_version", ""),
            controlImageAssetId = iv.optString("control_image_asset_id", ""),
        )
    }

    private fun downloadBytes(urlStr: String, bearerToken: String?): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                if (!bearerToken.isNullOrBlank()) {
                    setRequestProperty("Authorization", "Bearer $bearerToken")
                }
            }
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { readAllBytes(it) }
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun readAllUtf8(input: InputStream): String =
        readAllBytes(input).toString(Charsets.UTF_8)

    private fun readAllBytes(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    companion object {
        const val ENDPOINT_FILE_NAME = "cloud_endpoint.txt"
        const val LATEST_REQUEST_FILE_NAME = "latest_cloud_request.json"
    }
}
