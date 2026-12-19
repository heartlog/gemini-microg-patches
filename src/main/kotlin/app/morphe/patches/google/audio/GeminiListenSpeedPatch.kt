package app.morphe.patches.google.audio

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.matchAllMethodIndicesForEach
import app.morphe.patches.google.common.VersionHookRegistry
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction

private const val RUNTIME = "Lapp/geminipatch/extension/GeminiListenSpeed;"

/**
 * Adds persistent, live-adjustable playback speed control (0.5x–3.0x, pitch preserved)
 * for Gemini's Listen / Read Aloud feature by hooking Android AudioTrack, MediaPlayer,
 * and TextToSpeech calls. Leaves playback untouched at the default 1.0x speed.
 */
val geminiListenSpeedPatch = bytecodePatch(
    name = "Gemini Listen playback speed control",
    description = "Adds live speed control (0.75x–3.0x, pitch preserved) for Gemini Listen / Read Aloud audio. Controlled from the floating history button and WebView toolbar.",
    default = true
) {
    compatibleWith(*VersionHookRegistry.compatibility("com.google.android.googlequicksearchbox"))
    extendWith(java.util.function.Supplier {
        checkNotNull(VersionHookRegistry::class.java.classLoader.getResourceAsStream("extensions/gemini-listen-speed.bin")) {
            "Missing listen speed runtime extension"
        }
    })

    execute {
        VersionHookRegistry.requireProfile(packageMetadata)
        val virtualOps = listOf(Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_VIRTUAL_RANGE)
        var rewritten = 0

        fun rewrite(
            definingClass: String,
            name: String,
            parameters: List<String>,
            returnType: String,
            targetDescriptor: String,
            expectedRegisters: Int
        ) {
            val call = methodCall(
                definingClass = definingClass,
                name = name,
                parameters = parameters,
                returnType = returnType,
                opcodes = virtualOps
            )
            Fingerprint(
                filters = listOf(call),
                custom = { _, clazz -> !clazz.type.startsWith("Lapp/geminipatch/extension/") }
            ).matchAllMethodIndicesForEach(requireMatches = false) { index ->
                val instruction = instructions[index]
                val invocation = when (instruction) {
                    is FiveRegisterInstruction -> {
                        if (instruction.registerCount != expectedRegisters) return@matchAllMethodIndicesForEach
                        val regs = listOf(
                            instruction.registerC,
                            instruction.registerD,
                            instruction.registerE,
                            instruction.registerF,
                            instruction.registerG
                        ).take(instruction.registerCount).joinToString(", ") { "v$it" }
                        "invoke-static {$regs}"
                    }
                    is RegisterRangeInstruction -> {
                        if (instruction.registerCount != expectedRegisters) return@matchAllMethodIndicesForEach
                        val end = instruction.startRegister + instruction.registerCount - 1
                        "invoke-static/range {v${instruction.startRegister} .. v$end}"
                    }
                    else -> return@matchAllMethodIndicesForEach
                }
                replaceInstruction(index, "$invocation, $RUNTIME->$targetDescriptor")
                rewritten++
            }
        }

        rewrite(
            definingClass = "Landroid/media/AudioTrack;",
            name = "play",
            parameters = emptyList(),
            returnType = "V",
            targetDescriptor = "onAudioTrackPlay(Landroid/media/AudioTrack;)V",
            expectedRegisters = 1
        )
        rewrite(
            definingClass = "Landroid/media/AudioTrack;",
            name = "setPlaybackParams",
            parameters = listOf("Landroid/media/PlaybackParams;"),
            returnType = "V",
            targetDescriptor = "onAudioTrackSetPlaybackParams(Landroid/media/AudioTrack;Landroid/media/PlaybackParams;)V",
            expectedRegisters = 2
        )
        rewrite(
            definingClass = "Landroid/media/MediaPlayer;",
            name = "start",
            parameters = emptyList(),
            returnType = "V",
            targetDescriptor = "onMediaPlayerStart(Landroid/media/MediaPlayer;)V",
            expectedRegisters = 1
        )
        rewrite(
            definingClass = "Landroid/media/MediaPlayer;",
            name = "setPlaybackParams",
            parameters = listOf("Landroid/media/PlaybackParams;"),
            returnType = "V",
            targetDescriptor = "onMediaPlayerSetPlaybackParams(Landroid/media/MediaPlayer;Landroid/media/PlaybackParams;)V",
            expectedRegisters = 2
        )
        rewrite(
            definingClass = "Landroid/speech/tts/TextToSpeech;",
            name = "speak",
            parameters = listOf("Ljava/lang/CharSequence;", "I", "Landroid/os/Bundle;", "Ljava/lang/String;"),
            returnType = "I",
            targetDescriptor = "onTtsSpeak(Landroid/speech/tts/TextToSpeech;Ljava/lang/CharSequence;ILandroid/os/Bundle;Ljava/lang/String;)I",
            expectedRegisters = 5
        )

        println("[GeminiListenSpeed] Redirected $rewritten audio/TTS call sites for live speed control")
    }
}
