package io.github.vrcmteam.vrcm.mobilecore

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// `kotlin.concurrent.Volatile` explicitly: on the JVM the bare `@Volatile` resolves to `kotlin.jvm.Volatile`
// through the default imports, so an Android-only compile accepts it - and the iOS target then fails with
// `Unresolved reference 'Volatile'`. The multiplatform annotation is the one that works on both.
import kotlin.concurrent.Volatile

/**
 * 让核心返回的 401 能触发一次重新登录。
 *
 * 桌面端在收到 `runtimeVrchatAuthFailure` 时会用保存的凭据自动重登（`recover_background_auth_after_failure`），
 * 所以 token 过期时用户不会被踢回登录页。手机端原本也有一条 `recoverExpiredSession` 路径，但它挂在两处：
 *
 * * `VRCApiException(401)`——应用自己发请求时；
 * * `WebSocketApi` 的认证失败——应用的 Ktor WebSocket。
 *
 * 核心接管网络层之后，这两处都不会再触发：命令的 401 变成 `app__vrchat_*` 回包里的 `status: 401`，
 * 实时连接也在核心里。于是 401 只是一个错误提示，会话再也不会自愈。
 *
 * 这里是一个反向回调：客户端遇到 401 时问一次“能不能重登”，由 [io.github.vrcmteam.vrcm.service.AuthService]
 * 在启动时注册（它持有账号密码和会话锁）。放在单独的对象里，是为了不让 `VrcxCoreClient` 依赖 service 层。
 */
object CoreAuthRecovery {
    /** 串行化，避免一次 401 风暴里几十个请求同时触发重登。 */
    private val lock = Mutex()

    @Volatile
    private var handler: (suspend () -> Boolean)? = null

    fun install(handler: suspend () -> Boolean) {
        this.handler = handler
    }

    fun clear() {
        handler = null
    }

    /**
     * 尝试一次重新登录；成功返回 true，调用方应重试原命令。
     *
     * 同一时刻只允许一个重登在进行：同一批请求通常会一起 401，重登本身也走核心，重入会让它互相等待。
     */
    suspend fun tryRecover(): Boolean {
        val current = handler ?: return false
        if (!lock.tryLock()) return false
        return try {
            current()
        } catch (error: Throwable) {
            println("[VrcxCore] auth recovery failed: ${error::class.simpleName}: ${error.message}")
            false
        } finally {
            lock.unlock()
        }
    }
}
