package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.core.app.NativeWindowId
import dev.sebastiano.spectre.core.app.ProviderFrameId
import dev.sebastiano.spectre.core.app.SnapshotRef
import dev.sebastiano.spectre.core.app.WindowBinding
import java.nio.charset.StandardCharsets
import java.util.Base64

/** Opaque token encoding for app-session snapshot refs. */
internal object AppSnapshotRefCodec {
    private const val FIELD_COUNT = 4

    private val encoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder: Base64.Decoder = Base64.getUrlDecoder()

    fun encode(ref: SnapshotRef): String {
        val payload =
            listOf(
                    ref.sessionId,
                    encodeBinding(ref.windowBinding),
                    ref.snapshotId.toString(),
                    ref.nodeKey,
                )
                .joinToString(".") { field -> encoder.encodeToString(field.toByteArray(UTF_8)) }
        return payload
    }

    fun decode(token: String): SnapshotRef {
        val fields = token.split('.')
        require(fields.size == FIELD_COUNT) { "invalid snapshot ref" }
        val decoded = fields.map { field -> String(decoder.decode(field), UTF_8) }
        val sessionId = decoded[0].also { require(it.isNotBlank()) { "invalid snapshot session" } }
        val binding = decodeBinding(decoded[1])
        val snapshotId =
            decoded[2].toLongOrNull()?.takeIf { it >= 0 }
                ?: throw IllegalArgumentException("invalid snapshot id")
        val nodeKey = decoded[3].also { require(it.isNotBlank()) { "invalid snapshot node key" } }
        return SnapshotRef(sessionId, binding, snapshotId, nodeKey)
    }

    private fun encodeBinding(binding: WindowBinding): String =
        when (binding) {
            is WindowBinding.NativeWindow -> "native:" + encodeNative(binding.nativeWindowId)
            is WindowBinding.ProviderFrame -> "provider:" + binding.providerFrameId.value
            is WindowBinding.Joined ->
                "joined:" +
                    encodeNative(binding.nativeWindowId) +
                    ":" +
                    binding.providerFrameId.value
        }

    private fun decodeBinding(encoded: String): WindowBinding =
        when {
            encoded.startsWith("provider:") ->
                WindowBinding.ProviderFrame(ProviderFrameId(encoded.removePrefix("provider:")))
            encoded.startsWith("native:") ->
                WindowBinding.NativeWindow(decodeNative(encoded.removePrefix("native:")))
            encoded.startsWith("joined:") -> {
                val rest = encoded.removePrefix("joined:")
                val split = rest.lastIndexOf(':')
                require(split > 0) { "invalid joined binding" }
                WindowBinding.Joined(
                    decodeNative(rest.substring(0, split)),
                    ProviderFrameId(rest.substring(split + 1)),
                )
            }
            else -> throw IllegalArgumentException("unknown window binding")
        }

    private fun encodeNative(id: NativeWindowId): String =
        when (id) {
            is NativeWindowId.MacOs -> "mac:${id.cgWindowId}"
            is NativeWindowId.Windows -> "windows:${id.hwnd}"
            is NativeWindowId.X11 -> "x11:${id.xid}"
        }

    private fun decodeNative(encoded: String): NativeWindowId =
        when {
            encoded.startsWith("mac:") ->
                NativeWindowId.MacOs(encoded.removePrefix("mac:").toLong())
            encoded.startsWith("windows:") ->
                NativeWindowId.Windows(encoded.removePrefix("windows:").toLong())
            encoded.startsWith("x11:") -> NativeWindowId.X11(encoded.removePrefix("x11:").toLong())
            else -> throw IllegalArgumentException("unknown native window id")
        }

    private val UTF_8 = StandardCharsets.UTF_8
}
