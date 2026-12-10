package com.acsmanager.pro.shizuku

import android.content.Context
import android.os.Binder
import android.os.Parcel
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Shizuku UserService：在 shell(uid 2000) / root(uid 0) 身份的独立进程中执行系统命令。
 *
 * 依据 Shizuku-API 官方指南：13.1.1 起官方废弃、13.1.5 移除 `Shizuku.newProcess`，
 * 「执行命令」应改用 UserService（可以在高权限进程里跑自己的 Java 代码）。
 * 本类实现 IBinder（继承 [Binder]），由 Shizuku 服务端反射实例化并作为用户服务运行；
 * 客户端通过 [TRANSACTION_EXEC] 同步事务取得命令输出。
 *
 * 注意：用户服务进程不是有效的 Android 应用进程，不能使用 registerReceiver /
 * getContentResolver 等需要完整应用上下文的 API；这里只使用纯 Java 进程/流 API，
 * 不依赖任何高版本 Android 方法（兼容 API 21+ 设备）。
 *
 * 本类由 R8 规则 `-keep class com.acsmanager.pro.shizuku.CommandService` 保留，
 * 否则混淆后 Shizuku 服务端按类名反射加载会失败。
 */
@Suppress("UNUSED_PARAMETER")
class CommandService() : Binder() {

    /**
     * Shizuku v13 会优先尝试「带 Context 参数」的构造函数（官方 demo 同样实现），
     * 更早版本使用无参构造。两个都提供以兼容不同服务端版本。
     */
    constructor(context: Context) : this()

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        return when (code) {
            TRANSACTION_EXEC -> {
                data.enforceInterface(DESCRIPTOR)
                val args = data.createStringArray()
                val out = if (args.isNullOrEmpty()) null else exec(args, EXEC_TIMEOUT_SEC)
                reply?.writeNoException()
                reply?.writeString(out)
                true
            }
            // Shizuku 服务端在用户服务被替换/销毁时下发 destroy 事务。
            // 官方约定：aidl 中声明为 16777114，实际事务码为 16777115，两者都接受。
            TRANSACTION_DESTROY, TRANSACTION_DESTROY_AIDL -> {
                System.exit(0)
                true
            }
            else -> super.onTransact(code, data, reply, flags)
        }
    }

    /** 执行命令并读取合并后的 stdout/stderr；超时返回 null（视为失败）。 */
    private fun exec(args: Array<String>, timeoutSec: Long): String? {
        var proc: Process? = null
        val output = StringBuilder()
        return try {
            proc = ProcessBuilder(*args).redirectErrorStream(true).start()
            val p = proc
            val reader = Thread {
                try {
                    BufferedReader(InputStreamReader(p.inputStream)).use { br ->
                        while (true) {
                            val line = br.readLine() ?: break
                            synchronized(output) { output.append(line).append('\n') }
                        }
                    }
                } catch (_: Throwable) {
                    // 进程被强杀时流提前关闭，属正常路径
                }
            }.apply {
                isDaemon = true
                name = "acs-us-reader"
                start()
            }

            // 不依赖 Process.waitFor(long, TimeUnit)（API 26 才加入），改用独立线程 + join 超时
            val waiter = Thread {
                try { p.waitFor() } catch (_: Throwable) {}
            }.apply {
                isDaemon = true
                name = "acs-us-wait"
                start()
            }
            waiter.join(timeoutSec * 1000L)
            if (waiter.isAlive) {
                p.destroy()
                null
            } else {
                reader.join(1000L)
                synchronized(output) { output.toString().trim() }
            }
        } catch (t: Throwable) {
            null
        } finally {
            try { proc?.destroy() } catch (_: Throwable) {}
        }
    }

    companion object {
        const val DESCRIPTOR = "com.acsmanager.pro.shizuku.ICommandService"
        /** IBinder.FIRST_CALL_TRANSACTION = 1，与官方 demo 自定义事务码一致。 */
        const val TRANSACTION_EXEC = 1
        const val TRANSACTION_DESTROY = 16777115
        const val TRANSACTION_DESTROY_AIDL = 16777114
        private const val EXEC_TIMEOUT_SEC = 10L
    }
}
