package com.sensorforward.bridge.sensor

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.xiaomi.xms.wearable.Wearable
import com.xiaomi.xms.wearable.auth.AuthApi
import com.xiaomi.xms.wearable.auth.Permission
import com.xiaomi.xms.wearable.message.MessageApi
import com.xiaomi.xms.wearable.message.OnMessageReceivedListener
import com.xiaomi.xms.wearable.node.Node
import com.xiaomi.xms.wearable.node.NodeApi
import com.xiaomi.xms.wearable.service.OnServiceConnectionListener
import com.xiaomi.xms.wearable.service.ServiceApi
import java.nio.charset.StandardCharsets

/**
 * Thin wrapper around the Xiaomi Wearable SDK (message channel to the Vela watch app).
 * Requires the watch RPK and this APK to share the same package name and signing certificate.
 */
class WearableController(context: Context, private val callback: Callback) {

    interface Callback {
        fun onLog(line: String)
        fun onNode(id: String, name: String, wearAppInstalled: Boolean)
        fun onPayload(bytes: ByteArray)
        fun onStatus(text: String, ready: Boolean)
    }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    private var authApi: AuthApi? = null
    private var messageApi: MessageApi? = null
    private var nodeApi: NodeApi? = null
    private var serviceApi: ServiceApi? = null

    private var serviceListener: OnServiceConnectionListener? = null
    private var listener: OnMessageReceivedListener? = null

    @Volatile private var nodeId: String? = null
    private var nodeName: String? = null
    @Volatile private var listenerRegistered = false
    private var listenAttempts = 0
    private var generation = 0

    fun nodeId(): String? = nodeId
    fun isListening(): Boolean = listenerRegistered
    fun isReady(): Boolean = listenerRegistered

    fun connect() {
        startConnect(true)
    }

    private fun startConnect(verbose: Boolean) {
        generation++
        val gen = generation
        nodeId = null
        listenerRegistered = false
        listenAttempts = 0
        initApis()
        val api = nodeApi ?: return
        status("搜索手环", false)
        try {
            api.connectedNodes.addOnSuccessListener { list: List<Node> ->
                if (gen != generation) return@addOnSuccessListener
                onNodes(list, gen)
            }.addOnFailureListener { e: Exception ->
                if (gen != generation) return@addOnFailureListener
                status("手环未连接", false)
                if (verbose) {
                    log("getConnectedNodes 失败: " + describe(e))
                    log("请确认已安装并登录小米运动健康、手环已连接；手机与手环需安装同一版本的两个新包")
                }
                // Quiet periodic retry: the wearable service may not be bound yet at app launch.
                main.postDelayed({
                    if (gen == generation && nodeId == null && !listenerRegistered) startConnect(false)
                }, 3000L)
            }
        } catch (t: Throwable) {
            fail("查找节点异常: " + t.message)
        }
    }

    private fun initApis() {
        if (nodeApi != null) return
        try {
            nodeApi = Wearable.getNodeApi(appContext)
            messageApi = Wearable.getMessageApi(appContext)
            authApi = Wearable.getAuthApi(appContext)
            serviceApi = Wearable.getServiceApi(appContext)
            registerServiceListener()
        } catch (t: Throwable) {
            fail("SDK 初始化失败: " + t.message)
        }
    }

    private fun onNodes(list: List<Node>?, gen: Int) {
        if (list.isNullOrEmpty()) {
            status("未连接手环", false)
            log("未发现节点：请打开小米运动健康并保持手环连接")
            return
        }
        if (list.size == 1) {
            val n = list[0]
            selectNode(n, gen)
            return
        }
        // Prefer the first node that already has our watch app installed.
        pickFirstWithApp(list, 0, gen)
    }

    private fun pickFirstWithApp(list: List<Node>, index: Int, gen: Int) {
        if (gen != generation) return
        if (index >= list.size) {
            selectNode(list[0], gen)
            return
        }
        val n = list[index]
        try {
            nodeApi?.isWearAppInstalled(n.id)?.addOnSuccessListener { installed: Boolean ->
                if (gen != generation) return@addOnSuccessListener
                if (installed && nodeId == null) {
                    selectNode(n, gen)
                } else if (index + 1 >= list.size) {
                    if (nodeId == null) selectNode(list[0], gen)
                } else {
                    pickFirstWithApp(list, index + 1, gen)
                }
            }?.addOnFailureListener {
                if (gen != generation) return@addOnFailureListener
                if (index + 1 >= list.size) {
                    if (nodeId == null) selectNode(list[0], gen)
                } else {
                    pickFirstWithApp(list, index + 1, gen)
                }
            }
        } catch (_: Throwable) {
            if (index + 1 >= list.size) selectNode(list[0], gen)
            else pickFirstWithApp(list, index + 1, gen)
        }
    }

    private fun selectNode(node: Node, gen: Int) {
        if (gen != generation || nodeId != null) return
        nodeId = node.id
        nodeName = node.name
        log("发现节点 ${node.name} (${node.id})")
        checkWearApp(node)
        ensurePermissionThenListen()
    }

    private fun registerServiceListener() {
        if (serviceListener != null) return
        val l = object : OnServiceConnectionListener {
            override fun onServiceConnected() {
                log("穿戴服务已连接")
                if (nodeId == null) {
                    connect()
                } else {
                    listenerRegistered = false
                    listenAttempts = 0
                    registerListener()
                }
            }

            override fun onServiceDisconnected() {
                listenerRegistered = false
                status("服务已断开", false)
                log("穿戴服务已断开")
            }
        }
        serviceListener = l
        try {
            serviceApi?.registerServiceConnectionListener(l)
        } catch (t: Throwable) {
            log("注册服务监听失败: " + t.message)
        }
    }

    private fun checkWearApp(node: Node) {
        try {
            nodeApi?.isWearAppInstalled(node.id)?.addOnSuccessListener { installed: Boolean ->
                node(node.id, node.name, installed)
                if (!installed) {
                    log("手环上未安装或未打开对应应用，请确认包名一致：${node.id}")
                }
            }?.addOnFailureListener {
                node(node.id, node.name, false)
            }
        } catch (_: Throwable) {
        }
    }

    private fun node(id: String, name: String?, installed: Boolean) {
        main.post { callback.onNode(id, name ?: "", installed) }
    }

    private fun ensurePermissionThenListen() {
        val id = nodeId ?: return
        try {
            authApi?.checkPermission(id, Permission.DEVICE_MANAGER)?.addOnSuccessListener { granted: Boolean ->
                if (granted) registerListener() else requestPermission()
            }?.addOnFailureListener { e: Exception ->
                log("checkPermission 失败: " + describe(e))
                registerListener()
            }
        } catch (t: Throwable) {
            log("权限检查异常: " + t.message)
            registerListener()
        }
    }

    private fun requestPermission() {
        val id = nodeId ?: return
        try {
            status("等待授权", false)
            authApi?.requestPermission(id, Permission.DEVICE_MANAGER)?.addOnSuccessListener { perms: Array<Permission> ->
                log("已获得授权: ${perms.size} 项")
                registerListener()
            }?.addOnFailureListener { e: Exception ->
                status("授权失败", false)
                log("requestPermission 失败: " + describe(e))
            }
        } catch (t: Throwable) {
            log("requestPermission 异常: " + t.message)
        }
    }

    private fun registerListener() {
        if (listenerRegistered) {
            status("监听中", true)
            return
        }
        if (listenAttempts >= 3) {
            status("监听失败", false)
            log("addListener 连续失败 $listenAttempts 次，请点「重新连接」")
            return
        }
        val id = nodeId ?: return
        listenAttempts++
        try {
            val activeListener: OnMessageReceivedListener = listener ?: OnMessageReceivedListener { _: String, data: ByteArray? ->
                if (data != null) {
                    main.post { callback.onPayload(data) }
                }
            }.also { listener = it }
            messageApi?.addListener(id, activeListener)?.addOnSuccessListener { _: Void? ->
                listenerRegistered = true
                listenAttempts = 0
                status("监听中", true)
                log("消息监听已注册（$nodeName）")
                send(ProtocolCommands.ping(), false)
            }?.addOnFailureListener { e: Exception ->
                listenerRegistered = false
                status("监听未就绪", false)
                log("addListener 失败($listenAttempts): " + describe(e))
                main.postDelayed({ registerListener() }, 1200L)
            }
        } catch (t: Throwable) {
            listenerRegistered = false
            log("注册监听异常: " + t.message)
            main.postDelayed({ registerListener() }, 1200L)
        }
    }

    fun send(bytes: ByteArray): Boolean = send(bytes, true)
    fun sendQuiet(bytes: ByteArray): Boolean = send(bytes, false)

    private fun send(bytes: ByteArray, verbose: Boolean): Boolean {
        val api = messageApi
        val id = nodeId
        if (api == null || id == null) {
            if (verbose) log("发送失败：尚未连接手环")
            return false
        }
        return try {
            api.sendMessage(id, bytes).addOnSuccessListener { _: Void? ->
                if (verbose) log("→ " + String(bytes, StandardCharsets.UTF_8))
            }.addOnFailureListener { e: Exception ->
                if (verbose) log("发送失败: " + describe(e))
            }
            true
        } catch (t: Throwable) {
            if (verbose) log("发送异常: " + t.message)
            false
        }
    }

    fun disconnect() {
        generation++
        try {
            if (listenerRegistered) messageApi?.removeListener(nodeId ?: "")
        } catch (_: Throwable) {
        }
        listenerRegistered = false
        listener = null
        listenAttempts = 0
    }

    private fun status(text: String, ready: Boolean) {
        main.post { callback.onStatus(text, ready) }
    }

    private fun log(line: String) {
        Log.i(TAG, line)
        main.post { callback.onLog(line) }
    }

    private fun fail(msg: String) {
        status("连接异常", false)
        log(msg)
    }

    private fun describe(t: Throwable?): String {
        if (t == null) return "未知错误"
        val name = t.javaClass.simpleName
        val msg = t.message
        val base = if (msg == null) name else "$name($msg)"
        val hint = when (name) {
            "SignatureVerifyFailedException" ->
                " [签名不一致：请卸载手环上的旧版应用，重新安装与手机 APK 同签名的新版 RPK；手机端也要确认装的是同一次构建的 APK]"
            "PermissionDeniedException" ->
                " [权限被拒绝：请在小米运动健康中允许本应用的设备管理/数据权限]"
            "AppNotInstalledException" ->
                " [手环上未安装对应的手表应用，或包名不一致]"
            "DeviceDisconnectedException" ->
                " [手环连接已断开]"
            else -> ""
        }
        return base + hint
    }

    companion object {
        private const val TAG = "SensorForward"
    }

    /** Small command helper so this class has no dependency on the model package. */
    object ProtocolCommands {
        fun ping(): ByteArray = "{\"t\":\"cmd\",\"c\":\"ping\"}".toByteArray(StandardCharsets.UTF_8)
    }
}
