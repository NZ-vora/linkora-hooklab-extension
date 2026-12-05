package dev.nzvora.linkora.extension.hooklab

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import top.linkora.module.contract.ILinkoraExtension
import top.linkora.module.contract.LinkoraPreviewContract
import top.linkora.module.contract.LinkoraWire

class HookLabExtensionService : Service() {
    private val binder = object : ILinkoraExtension.Stub() {
        override fun protocolVersion(): Int = LinkoraPreviewContract.PROTOCOL_VERSION

        override fun descriptor(): String {
            LinkoraHostVerifier.enforce(this@HookLabExtensionService)
            return LinkoraWire.encode(descriptorFields)
        }

        override fun createRuntimeRequest(request: String): String {
            LinkoraHostVerifier.enforce(this@HookLabExtensionService)
            val fields = LinkoraWire.decode(request)
            syncProjectSelection(fields)
            val snap = HookLabStore.snapshot(this@HookLabExtensionService)
            return LinkoraWire.encode(
                linkedMapOf(
                    "requiredCapability" to REQUIRED_CAPABILITY,
                    "projectId" to snap.projectId,
                    "projectName" to snap.projectName,
                    "localPort" to snap.localPort.toString(),
                    "projectSource" to snap.projectSource,
                    "message" to fields["message"].orEmpty().take(256),
                    "extensionUid" to Process.myUid().toString(),
                    "proxy.status" to if (snap.proxyRunning) "running" else "stopped",
                    "proxy.listenUrl" to "http://127.0.0.1:${snap.proxyPort}/",
                    "proxy.mode" to snap.captureMode.wireValue,
                    "proxy.authRequired" to snap.requireAuthToken.toString(),
                    "capture.count" to snap.totalCaptured.toString(),
                ),
            )
        }

        override fun acceptRuntimeResult(result: String): String {
            LinkoraHostVerifier.enforce(this@HookLabExtensionService)
            val fields = LinkoraWire.decode(result)
            syncProjectSelection(fields)
            val sessionId = fields["sessionId"].orEmpty().take(128)
            val snap = HookLabStore.snapshot(this@HookLabExtensionService)
            return LinkoraWire.encode(
                linkedMapOf(
                    "accepted" to sessionId.isNotBlank().toString(),
                    "runtimeSessionId" to sessionId,
                    "runtimeUrl" to fields["url"].orEmpty().take(512),
                    "extensionUid" to Process.myUid().toString(),
                    "projectId" to snap.projectId,
                    "projectName" to snap.projectName,
                    "localPort" to snap.localPort.toString(),
                    "proxy.status" to if (snap.proxyRunning) "running" else "stopped",
                    "proxy.listenUrl" to "http://127.0.0.1:${snap.proxyPort}/",
                    "proxy.mode" to snap.captureMode.wireValue,
                    "proxy.authRequired" to snap.requireAuthToken.toString(),
                    "capture.count" to snap.totalCaptured.toString(),
                ),
            )
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private fun syncProjectSelection(fields: Map<String, String>) {
        val projectId = fields["projectId"]?.trim().orEmpty()
        val projectName = fields["projectName"]?.trim().takeUnless { it.isNullOrEmpty() }
            ?: fields["name"]?.trim().orEmpty()
        val localPort = fields["localPort"]?.toIntOrNull()?.takeIf { it in 1..65535 }
            ?: fields["port"]?.toIntOrNull()?.takeIf { it in 1..65535 }
            ?: HookLabFormatter.parsePortFromUrl(fields["url"])
            ?: HookLabFormatter.parsePortFromUrl(fields["runtimeUrl"])
            ?: 0
        if (projectId.isNotEmpty() || projectName.isNotEmpty() || localPort > 0) {
            HookLabStore.applyHostProject(
                context = this,
                projectId = projectId,
                projectName = projectName,
                localPort = localPort,
                source = HookLabSnapshot.SOURCE_LINKORA,
            )
        }
    }

    companion object {
        const val REQUIRED_CAPABILITY = "runtime.http.execute.v1"
        val descriptorFields = linkedMapOf(
            "id" to "community.nzvora.hooklab",
            "name" to "HookLab HTTP Inspector",
            "version" to "0.1.1",
            "protocol.min" to "2",
            "protocol.max" to "2",
            "provides" to "http.inspect.capture.v1,webhook.replay.v1",
            "requires" to REQUIRED_CAPABILITY,
        )
    }
}
