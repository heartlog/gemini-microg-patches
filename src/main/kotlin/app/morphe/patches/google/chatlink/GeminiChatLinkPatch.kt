package app.morphe.patches.google.chatlink

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patches.google.common.HookId
import app.morphe.patches.google.common.VersionHookRegistry
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction

/** Adds a subtle draggable button on Gemini MainActivity to copy or open the chat URL in a browser. */
val geminiChatLinkPatch = bytecodePatch(
    name = "Copy Gemini chat link (open in browser)",
    description = "Adds a draggable button with persistent backup chat history (searchable, pin, rename, Markdown export), one-tap chat link copy, and quick web shortcuts for History, Gems/Skills, and Scheduled Actions.",
    default = true
) {
    compatibleWith(*VersionHookRegistry.compatibility("com.google.android.googlequicksearchbox"))
    extendWith(java.util.function.Supplier {
        checkNotNull(VersionHookRegistry::class.java.classLoader.getResourceAsStream("extensions/gemini-chat-link.bin")) {
            "Missing chat link runtime extension"
        }
    })
    execute {
        val spec = VersionHookRegistry.target(HookId.MICROG_RUNTIME_PERMISSIONS, packageMetadata)
        val activity = mutableClassDefBy(classDefByOrNull(
            requireNotNull(spec.className)
        ) ?: error("Gemini MainActivity not found"))
        val method = activity.methods.single { spec.matches(it) }
        val registers = method.implementation?.registerCount ?: error("Missing onCreate body")
        check(registers in spec.int("minRegisters")..spec.int("maxRegisters")) { "Unsupported onCreate register layout: $registers" }
        val exits = method.instructions.withIndex().filter { it.value.opcode == Opcode.RETURN_VOID }.map { it.index }
        check(exits.size == spec.expectedMatches) { "Expected one onCreate exit, found ${exits.size}" }
        val receiver = spec.integers["activityAlias"]?.let { "v$it" } ?: "p0"
        val receiverRegister = spec.integers["activityAlias"] ?: (registers - spec.int("thisParameterOffset"))
        val insertion = method.instructions.indexOfLast { instruction ->
            instruction.opcode == Opcode.IPUT_BOOLEAN &&
                (instruction as? ReferenceInstruction)?.reference.toString() == "${activity.type}->${spec.fieldName}:${spec.fieldType}" &&
                (instruction as TwoRegisterInstruction).registerB == receiverRegister
        } + 1
        check(insertion > 0 && insertion < exits.single()) { "Missing onCreate completion flag" }
        check(receiverRegister <= 15)
        method.addInstructions(
            insertion,
            "invoke-static {$receiver}, Lapp/geminipatch/extension/GeminiChatLink;->attach(Landroid/app/Activity;)V"
        )
        println("[GeminiChatLink] Attached floating chat-link button to MainActivity.onCreate")
    }
}
