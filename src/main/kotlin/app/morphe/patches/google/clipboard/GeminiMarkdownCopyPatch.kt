package app.morphe.patches.google.clipboard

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

private const val RUNTIME = "Lapp/geminipatch/extension/GeminiMarkdownCopy;"
private const val NEW_PLAIN_TEXT = "newPlainText(Ljava/lang/CharSequence;Ljava/lang/CharSequence;)Landroid/content/ClipData;"
private const val SET_PRIMARY_CLIP = "setPrimaryClip(Landroid/content/ClipboardManager;Landroid/content/ClipData;)V"

/**
 * Converts Android Spanned rich text copied via ClipData.newPlainText / ClipboardManager.setPrimaryClip
 * back into clean Markdown (headings, bold, italic, strikethrough, code, links, quotes, bullets).
 *
 * Plain String payloads pass through untouched. Full server-raw Markdown (tables, code fence
 * language tags, LaTeX math) requires an APK-verified hook on Gemini's response copy handler.
 */
val geminiMarkdownCopyPatch = bytecodePatch(
    name = "Copy Gemini responses as Markdown",
    description = "Converts copied Android Spanned rich text into Markdown (headings, bold, italic, strikethrough, code, links, quotes, lists). Plain strings pass through unchanged.",
    default = false
) {
    compatibleWith(*VersionHookRegistry.compatibility("com.google.android.googlequicksearchbox"))
    extendWith(java.util.function.Supplier {
        checkNotNull(VersionHookRegistry::class.java.classLoader.getResourceAsStream("extensions/gemini-markdown-copy.bin"))
    })

    execute {
        VersionHookRegistry.requireProfile(packageMetadata)
        val staticOps = listOf(Opcode.INVOKE_STATIC, Opcode.INVOKE_STATIC_RANGE)
        val virtualOps = listOf(Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_VIRTUAL_RANGE)
        var rewritten = 0

        fun rewrite(
            definingClass: String,
            name: String,
            parameters: List<String>,
            returnType: String,
            opcodes: List<Opcode>,
            targetDescriptor: String,
            expectedRegisters: Int
        ) {
            val call = methodCall(
                definingClass = definingClass,
                name = name,
                parameters = parameters,
                returnType = returnType,
                opcodes = opcodes
            )
            Fingerprint(
                filters = listOf(call),
                custom = { _, clazz -> !clazz.type.startsWith("Lapp/geminipatch/extension/") }
            ).matchAllMethodIndicesForEach(requireMatches = false) { index ->
                val instruction = instructions[index]
                val invocation = when (instruction) {
                    is FiveRegisterInstruction -> {
                        check(instruction.registerCount == expectedRegisters)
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
                        check(instruction.registerCount == expectedRegisters)
                        val end = instruction.startRegister + instruction.registerCount - 1
                        "invoke-static/range {v${instruction.startRegister} .. v$end}"
                    }
                    else -> error("Unexpected clipboard invocation: $instruction")
                }
                replaceInstruction(index, "$invocation, $RUNTIME->$targetDescriptor")
                rewritten++
            }
        }

        rewrite(
            definingClass = "Landroid/content/ClipData;",
            name = "newPlainText",
            parameters = listOf("Ljava/lang/CharSequence;", "Ljava/lang/CharSequence;"),
            returnType = "Landroid/content/ClipData;",
            opcodes = staticOps,
            targetDescriptor = NEW_PLAIN_TEXT,
            expectedRegisters = 2
        )
        rewrite(
            definingClass = "Landroid/content/ClipboardManager;",
            name = "setPrimaryClip",
            parameters = listOf("Landroid/content/ClipData;"),
            returnType = "V",
            opcodes = virtualOps,
            targetDescriptor = SET_PRIMARY_CLIP,
            expectedRegisters = 2
        )

        check(rewritten > 0) { "No clipboard copy call sites found" }
        println("[GeminiMarkdownCopy] Redirected $rewritten clipboard call sites to Markdown converter")
    }
}
