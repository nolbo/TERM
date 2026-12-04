package dev.terminal.runtime.rootless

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

        /** Fallback reason when this Environment's ue2 engine could not be resolved from the APK. */
        internal const val UE2_UNAVAILABLE =
            "이 실행환경의 Userspace 엔진 v2(ue2)를 준비하지 못했습니다. 실행환경을 다시 확인하세요"

        fun isKnown(engine: String?): Boolean = engine == null || engine == UE2
    }
}
