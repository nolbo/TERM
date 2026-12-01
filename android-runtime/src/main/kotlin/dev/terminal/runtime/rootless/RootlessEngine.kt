package dev.terminal.runtime.rootless

import dev.terminal.runtime.session.SessionRuntime
import java.io.File

/**
 * The APK executable that runs one Rootless Environment's guest. An Environment records its
 * engine once, at creation, and is never reopened with another one: a ue2 failure never falls
 * back to PRoot (docs/USERSPACE_ENGINE_V2_DESIGN.md §11).
 */
sealed interface RootlessEngine {
    /** The executable passed as argv[0]. */
    val executable: File

    /** The product's default engine: ptrace PRoot with its APK-owned loader. */
    data class Proot(val proot: File, val loader: File) : RootlessEngine {
        override val executable: File get() = proot
    }

    /** The in-process Userspace engine v2 (`libue2.so`). It is its own loader. */
    data class Ue2(override val executable: File) : RootlessEngine

    companion object {
        /** The only engine value an Environment record may carry; absent means PRoot. */
        const val UE2 = "ue2"

        /** APK executable name resolved through the NativeExecutableLoader allow-list. */
        internal const val UE2_EXECUTABLE = "ue2"

        /** Builds without the payload cannot open an Environment created for ue2. */
        internal const val UE2_NOT_INCLUDED =
            "이 실행환경은 Userspace 엔진 v2(ue2)로 만들어졌습니다. ue2가 포함된 앱 빌드에서만 열 수 있습니다"

        fun isKnown(engine: String?): Boolean = engine == null || engine == UE2

        /**
         * The engine recorded for an Environment the app creates fresh. Migrated, restored and
         * legacy storages never come through here and stay on PRoot.
         */
        fun forNewEnvironment(runtime: SessionRuntime): String? =
            if (dev.terminal.runtime.BuildConfig.ROOTLESS_ENGINE_V2_DEFAULT && runtime in ROOTLESS_RUNTIMES) UE2 else null

        private val ROOTLESS_RUNTIMES = setOf(SessionRuntime.ROOTLESS, SessionRuntime.ROOTLESS_UBUNTU, SessionRuntime.ROOTLESS_ARCH)
    }
}
