package io.github.vrcmteam.vrcm

import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.setUnhandledExceptionHook
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDomainMask
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs

/**
 * 把未捕获的 Kotlin 异常写到 Documents/ios-crash.log，供真机上排查。
 *
 * 为什么需要它：iOS 的 `.ips` 崩溃日志里只有符号化的栈，没有异常消息（Kotlin 的 message 只进 stderr，
 * 而侧载设备看不到控制台）。动态页在 iOS 上抛的是 `IllegalArgumentException`，Compose 内部用
 * `requirePrecondition` 抛它，具体文案决定了是哪一条约束——没有文案就只能猜。
 *
 * `UIFileSharingEnabled` 已打开，所以这个文件可以从「文件」App 里直接拷出来。
 * 用 POSIX 而不是 ObjC 桥接，是因为这里只需要追加文本，字符串到 `NSString` 的转换在 Kotlin/Native 上更啰嗦。
 */
@OptIn(ExperimentalNativeApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)
fun InstallCrashLog() {
    setUnhandledExceptionHook { throwable ->
        runCatching {
            val documents = NSSearchPathForDirectoriesInDomains(
                NSDocumentDirectory,
                NSUserDomainMask,
                true,
            ).first() as String
            val text = buildString {
                appendLine("=== unhandled exception ===")
                appendLine("${throwable::class.simpleName}: ${throwable.message}")
                appendLine(throwable.stackTraceToString().take(6000))
                appendLine()
            }
            fopen("$documents/ios-crash.log", "a")?.let { file ->
                fputs(text, file)
                fclose(file)
            }
        }
    }
}
