package dev.terminal.runtime.session

import org.json.JSONObject
import java.util.UUID

/** Domain identity, independent of a profile, session, display name or filesystem path. */
@JvmInline
value class EnvironmentId(val value: String) {
    init {
        SessionStorage.validate(value)
        require(value != "legacy") { "Environment ID must be a UUID" }
    }
    override fun toString(): String = value
    companion object { fun create() = EnvironmentId(UUID.randomUUID().toString()) }
}

enum class EnvironmentRuntime { NATIVE, ROOTLESS, AVF }
enum class EnvironmentDistribution { DEBIAN, UBUNTU, ARCH;
    val avfDistribution get() = dev.terminal.image.AvfDistribution.valueOf(name)
}

/** Persistence handle only. It never supplies an arbitrary host path. */
data class EnvironmentStorage(val id: String) {
    init { SessionStorage.validate(id) }
}

/** Fixed layout/VM/engine identities; mutable runtime state belongs to the service owner.
 * [engine] is set only for Rootless Environments created for Userspace engine v2 ("ue2");
 * it is written only when present so existing records stay byte-identical.
 */
data class EnvironmentRuntimeMetadata(val rootfsLayout: String? = null, val vmInstanceId: String? = null,
    val engine: String? = null) {
    fun toJson() = JSONObject().apply {
        rootfsLayout?.let { put("rootfsLayout", it) }
        vmInstanceId?.let { put("vmInstanceId", it) }
        engine?.let { put("engine", it) }
    }
}

/** Where execution happens. All fields are immutable, including runtime-specific metadata. */
data class Environment(
    val id: EnvironmentId,
    val name: String,
    val runtime: EnvironmentRuntime,
    val distribution: EnvironmentDistribution?,
    val storage: EnvironmentStorage,
    val runtimeMetadata: EnvironmentRuntimeMetadata,
    val createdAt: Long,
    /** Host-owned export choice. Native still uses the app-wide Android permission. */
    val internalStorageAccess: Boolean = false,
) {
    init {
        require(name.isNotBlank() && name.length <= StorageRegistry.MAX_NAME_LENGTH && name.none { it.isISOControl() }) { "Invalid environment name" }
        require(createdAt >= 0)
        when (runtime) {
            EnvironmentRuntime.NATIVE -> require(distribution == null && runtimeMetadata == EnvironmentRuntimeMetadata())
            EnvironmentRuntime.ROOTLESS -> require(distribution != null &&
                runtimeMetadata.copy(engine = null) == EnvironmentRuntimeMetadata(rootfsLayout = "rootfs") &&
                dev.terminal.runtime.rootless.RootlessEngine.isKnown(runtimeMetadata.engine)) { "Invalid Rootless environment metadata" }
            EnvironmentRuntime.AVF -> require(distribution != null && runtimeMetadata.rootfsLayout == null &&
                runtimeMetadata.vmInstanceId in setOf("default", storage.id) && runtimeMetadata.engine == null) { "Invalid AVF environment metadata" }
        }
    }

    /** Transitional backend selector: Rootless distribution was historically encoded in runtime. */
    val sessionRuntime: SessionRuntime get() = when (runtime) {
        EnvironmentRuntime.NATIVE -> SessionRuntime.NATIVE
        EnvironmentRuntime.AVF -> SessionRuntime.AVF
        EnvironmentRuntime.ROOTLESS -> when (requireNotNull(distribution)) {
            EnvironmentDistribution.DEBIAN -> SessionRuntime.ROOTLESS
            EnvironmentDistribution.UBUNTU -> SessionRuntime.ROOTLESS_UBUNTU
            EnvironmentDistribution.ARCH -> SessionRuntime.ROOTLESS_ARCH
        }
    }
    val storageKey get() = StorageRegistry.Key(sessionRuntime, storage.id)

    fun toJson() = JSONObject().put("id", id.value).put("name", name).put("runtime", runtime.name)
        .put("distribution", distribution?.name ?: JSONObject.NULL).put("storageId", storage.id)
        .put("runtimeMetadata", runtimeMetadata.toJson()).put("createdAt", createdAt)
        .put("internalStorageAccess", internalStorageAccess)

    companion object {
        fun fromJson(json: JSONObject): Environment {
            val metadata = json.getJSONObject("runtimeMetadata")
            return Environment(EnvironmentId(json.getString("id")), json.getString("name"),
                EnvironmentRuntime.valueOf(json.getString("runtime")),
                json.optString("distribution").takeIf { !json.isNull("distribution") }?.let(EnvironmentDistribution::valueOf),
                EnvironmentStorage(json.getString("storageId")),
                EnvironmentRuntimeMetadata(metadata.optString("rootfsLayout").takeIf(String::isNotEmpty),
                    metadata.optString("vmInstanceId").takeIf(String::isNotEmpty),
                    // An unknown engine fails closed in init; it is never treated as PRoot.
                    if (metadata.has("engine")) metadata.getString("engine") else null), json.getLong("createdAt"),
                if (json.has("internalStorageAccess")) json.get("internalStorageAccess").also { require(it is Boolean) } as Boolean
                else true) // Existing records retain their common-permission behavior.
        }

        fun create(runtime: SessionRuntime, name: String, storageId: String = UUID.randomUUID().toString(),
            id: EnvironmentId = EnvironmentId.create(), vmInstanceId: String = storageId,
            createdAt: Long = System.currentTimeMillis(), internalStorageAccess: Boolean = false,
            avfDistribution: EnvironmentDistribution = EnvironmentDistribution.DEBIAN,
            /** Recorded once for a fresh Rootless Environment; null is PRoot. */
            rootlessEngine: String? = null): Environment = Environment(id, name,
            when (runtime) {
                SessionRuntime.NATIVE -> EnvironmentRuntime.NATIVE
                SessionRuntime.AVF -> EnvironmentRuntime.AVF
                else -> EnvironmentRuntime.ROOTLESS
            }, when (runtime) {
                SessionRuntime.NATIVE -> null
                SessionRuntime.AVF -> avfDistribution
                SessionRuntime.ROOTLESS_UBUNTU -> EnvironmentDistribution.UBUNTU
                SessionRuntime.ROOTLESS_ARCH -> EnvironmentDistribution.ARCH
                else -> EnvironmentDistribution.DEBIAN
            }, EnvironmentStorage(storageId), when (runtime) {
                SessionRuntime.NATIVE -> EnvironmentRuntimeMetadata()
                SessionRuntime.AVF -> EnvironmentRuntimeMetadata(vmInstanceId = vmInstanceId)
                else -> EnvironmentRuntimeMetadata(rootfsLayout = "rootfs", engine = rootlessEngine)
            }, createdAt, internalStorageAccess).also {
                require(rootlessEngine == null || it.runtime == EnvironmentRuntime.ROOTLESS) { "Only Rootless environments select an engine" }
            }

        internal fun migrationId(key: StorageRegistry.Key) = EnvironmentId(UUID.nameUUIDFromBytes(
            "terminal:environment:${key.runtime.wireName}:${key.storageId}".toByteArray(Charsets.UTF_8)).toString())
    }
}
