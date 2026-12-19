package app.morphe.patches.google.task

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patches.google.common.HookId
import app.morphe.patches.google.common.VersionHookRegistry
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

private const val MOBILE_USER_NAMESPACE = "com.google.android.apps.search.assistant.mobile.user"
private val MENDEL_FLAG_ID = Regex("^45\\d{6}$")

val geminiTaskHistoryPatch = bytecodePatch(
    name = "Restore Task conversations in Gemini history",
    description = "Includes Task conversations from your Gemini account in the history drawer.",
    default = true
) {
    compatibleWith(*VersionHookRegistry.compatibility("com.google.android.googlequicksearchbox", hook = HookId.GEMINI_TASK_HISTORY))
    extendWith(java.util.function.Supplier {
        checkNotNull(VersionHookRegistry::class.java.classLoader.getResourceAsStream("extensions/gemini-task-history.bin"))
    })
    execute {
        val spec = VersionHookRegistry.target(HookId.GEMINI_TASK_HISTORY, packageMetadata)
        val owner = mutableClassDefBy(classDefBy(requireNotNull(spec.className)))
        val history = owner.methods.single { spec.matches(it) }
        check(history.instructions.any {
            ((it as? ReferenceInstruction)?.reference as? StringReference)?.string?.startsWith(spec.anchorStrings.single()) == true
        })
        val caller = owner.methods.single { it.toString() == spec.methodSignatures.single() }
        val sites = caller.instructions.withIndex().filter { (_, instruction) ->
            val target = (instruction as? ReferenceInstruction)?.reference as? MethodReference
            instruction.opcode in setOf(Opcode.INVOKE_VIRTUAL_RANGE, Opcode.INVOKE_VIRTUAL) &&
                target?.toString() == history.toString()
        }
        check(sites.size == spec.expectedMatches)
        val types = history.parameterTypes.map(CharSequence::toString)
        check(types.size in setOf(3, 5) && types.all { it.startsWith("L") } && history.returnType == "Ljava/lang/Object;")
        val values = spec.values.filterKeys { !it.startsWith("older") }.mapValues { (_, value) ->
            if (value.startsWith("L") && value.endsWith(';')) {
                classDefBy(value)
                value.removePrefix("L").removeSuffix(";").replace('/', '.')
            } else value
        }
        spec.values["olderGoalsAdapter"]?.let { adapterOwner ->
            val adapterClass = mutableClassDefBy(classDefBy(adapterOwner))
            val native = adapterClass.methods.single { it.toString() == spec.value("olderGoalsMethod") }
            val nativeCode = checkNotNull(native.implementation)
            check(nativeCode.instructions.any {
                ((it as? ReferenceInstruction)?.reference as? StringReference)?.string == "listRemyGoals"
            })
            val dispatch = nativeCode.instructions.single {
                (it as? ReferenceInstruction)?.reference.toString() == spec.value("olderGoalsDispatch")
            } as RegisterRangeInstruction
            val nativeCall = (dispatch as ReferenceInstruction).reference as MethodReference
            val continuation = types.last()
            val continuationIndex = nativeCall.parameterTypes.indexOf(continuation)
            check(continuationIndex >= 0 && native.parameterTypes.size == 6)
            val continuationRegister = dispatch.startRegister + continuationIndex
            val copies = nativeCode.instructions.filterIsInstance<com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction>()
                .count {
                    it.opcode in setOf(Opcode.MOVE_OBJECT, Opcode.MOVE_OBJECT_FROM16, Opcode.MOVE_OBJECT_16) &&
                        it.registerB == nativeCode.registerCount - 1 && it.registerA == continuationRegister
                }
            check(copies == 1) { "Task RPC continuation copy changed" }
            val bridge = ImmutableMethod(
                adapterOwner, spec.value("goalsMethod"),
                (native.parameterTypes.dropLast(1) + continuation).map {
                    ImmutableMethodParameter(it.toString(), emptySet(), null)
                }, native.returnType, AccessFlags.PUBLIC.value or AccessFlags.SYNTHETIC.value,
                emptySet(), emptySet(), ImmutableMethodImplementation.of(nativeCode)
            )
            check(adapterClass.methods.none { it.name == bridge.name })
            adapterClass.methods.add(MutableMethod(bridge))
        }

        val configuration = (values + mapOf(
            "historyMethod" to history.name,
            "historyParameters" to types.joinToString("|") { it.binaryClassName() },
            "continuationClass" to types.last().binaryClassName()
        )).entries.joinToString(",") { (key, value) -> "$key=$value" }
        val name = "morpheLoadGeminiTaskHistory"
        val parameters = listOf(owner.type) + types
        check(owner.methods.none { it.name == name })
        val helper = MutableMethod(ImmutableMethod(
            owner.type, name, parameters.map { ImmutableMethodParameter(it, emptySet(), null) },
            history.returnType, AccessFlags.PRIVATE.value or AccessFlags.STATIC.value or AccessFlags.SYNTHETIC.value,
            emptySet(), emptySet(), ImmutableMethodImplementation(9, emptyList(), emptyList(), emptyList())
        ))
        helper.addInstructions(0, buildString {
            appendLine("const/4 v0, ${types.size}")
            appendLine("new-array v0, v0, [Ljava/lang/Object;")
            for (i in types.indices) {
                appendLine("const/4 v1, $i")
                appendLine("aput-object p${i + 1}, v0, v1")
            }
            appendLine("const-string v1, \"$configuration\"")
            appendLine("invoke-static {p0, v0, v1}, Lapp/geminipatch/extension/GeminiTaskHistory;->load(Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;")
            appendLine("move-result-object v0")
            appendLine("return-object v0")
        })
        owner.methods.add(helper)

        val descriptor = "${owner.type}->$name(${parameters.joinToString("")})${history.returnType}"
        for ((index, instruction) in sites) {
            val call = when (instruction) {
                is RegisterRangeInstruction -> {
                    check(instruction.registerCount == parameters.size)
                    val first = instruction.startRegister
                    val last = first + instruction.registerCount - 1
                    "invoke-static/range {v$first .. v$last}, $descriptor"
                }
                is FiveRegisterInstruction -> {
                    check(instruction.registerCount == parameters.size)
                    val args = listOf(instruction.registerC, instruction.registerD, instruction.registerE,
                        instruction.registerF, instruction.registerG).take(instruction.registerCount)
                    "invoke-static {${args.joinToString { "v$it" }}}, $descriptor"
                }
                else -> error("Unknown Gemini history call form")
            }
            caller.replaceInstruction(index, call)
        }
        val arg2Class = types.getOrNull(2)?.let { classDefByOrNull(it) }
        val arg2IsEnum = arg2Class != null && AccessFlags.ENUM.isSet(arg2Class.accessFlags)
        VersionHookRegistry.logHook(
            HookId.GEMINI_TASK_HISTORY,
            "args",
            "params=${types.joinToString(",")}, arg2Enum=$arg2IsEnum"
        )
        // Ensure NonPinned regular chat history is fetched at BOTH history filter creation
        // and the end of the Pinned page (docs/testing/issues-15-16.md).
        patchNonPinnedHistoryFlag(
            ownerType = owner.type,
            ownerMethods = owner.methods,
            history = history,
            caller = caller,
            anchorPrefix = spec.anchorStrings.single(),
            findClass = ::classDefByOrNull,
            mutableMethodsOf = { mutableClassDefBy(it).methods }
        )
        VersionHookRegistry.logHook(HookId.GEMINI_TASK_HISTORY, "profile", "native task history merge installed")
    }
}

private data class NonPinnedGuard(
    val branchIndex: Int,
    val direction: String,
    val forced: String,
    val methodRef: MethodReference?,
    val fieldRef: FieldReference?,
    val mendelFlagId: String?,
    val summary: String
)

private fun patchNonPinnedHistoryFlag(
    ownerType: String,
    ownerMethods: Collection<MutableMethod>,
    history: MutableMethod,
    caller: MutableMethod,
    anchorPrefix: String,
    findClass: (String) -> ClassDef?,
    mutableMethodsOf: (ClassDef) -> Collection<MutableMethod>
) {
    val body = history.instructions.toList()
    val offsets = IntArray(body.size)
    var cursor = 0
    for (i in body.indices) {
        offsets[i] = cursor
        cursor += body[i].codeUnits
    }
    val anchorIndex = body.indexOfFirst {
        ((it as? ReferenceInstruction)?.reference as? StringReference)?.string?.startsWith(anchorPrefix) == true
    }
    if (anchorIndex <= 1) {
        VersionHookRegistry.logHook(HookId.GEMINI_TASK_HISTORY, "nonpinned", "anchor not found in history method")
        return
    }
    val anchorOffset = offsets[anchorIndex]
    val anchorEnd = anchorOffset + body[anchorIndex].codeUnits
    val searchStart = maxOf(1, anchorIndex - 120)
    val invokeOps = setOf(
        Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_VIRTUAL_RANGE,
        Opcode.INVOKE_INTERFACE, Opcode.INVOKE_INTERFACE_RANGE,
        Opcode.INVOKE_DIRECT, Opcode.INVOKE_DIRECT_RANGE,
        Opcode.INVOKE_STATIC, Opcode.INVOKE_STATIC_RANGE
    )

    val allGuards = mutableListOf<NonPinnedGuard>()
    for (idx in searchStart until anchorIndex) {
        val branch = body[idx]
        if (branch.opcode != Opcode.IF_EQZ && branch.opcode != Opcode.IF_NEZ) continue
        if (branch !is OffsetInstruction || branch !is OneRegisterInstruction) continue
        val target = offsets[idx] + branch.codeOffset
        val direction = when {
            target > anchorEnd -> "skip"
            target in (anchorOffset - 24)..anchorOffset -> "enter"
            else -> continue
        }
        val forced = when {
            direction == "skip" && branch.opcode == Opcode.IF_EQZ -> "0x1"
            direction == "skip" && branch.opcode == Opcode.IF_NEZ -> "0x0"
            direction == "enter" && branch.opcode == Opcode.IF_EQZ -> "0x0"
            else -> "0x1"
        }
        var methodRef: MethodReference? = null
        var fieldRef: FieldReference? = null
        var mendelId: String? = null
        var prevOpName = "NONE"
        var targetReg = branch.registerA
        var scanIdx = idx - 1
        var steps = 0
        while (scanIdx >= 0 && steps < 4) {
            val prev = body[scanIdx]
            if (prev.opcode == Opcode.MOVE_RESULT && prev is OneRegisterInstruction && prev.registerA == targetReg) {
                prevOpName = prev.opcode.name
                val call = body.getOrNull(scanIdx - 1)
                val candidate = if (call != null && call.opcode in invokeOps) {
                    (call as? ReferenceInstruction)?.reference as? MethodReference
                } else null
                if (candidate != null && candidate.returnType == "Z") {
                    methodRef = candidate
                    mendelId = findMendelFlagId(candidate, findClass)
                }
                break
            } else if (prev.opcode == Opcode.IGET_BOOLEAN && prev is OneRegisterInstruction && prev.registerA == targetReg) {
                prevOpName = prev.opcode.name
                fieldRef = (prev as? ReferenceInstruction)?.reference as? FieldReference
                break
            } else if ((prev.opcode == Opcode.MOVE || prev.opcode == Opcode.MOVE_FROM16) &&
                prev is com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction &&
                prev.registerA == targetReg
            ) {
                targetReg = prev.registerB
                scanIdx--
                steps++
                continue
            } else if (prev.opcode == Opcode.NOP) {
                scanIdx--
                steps++
                continue
            } else {
                break
            }
        }
        if (methodRef == null && fieldRef == null) continue
        val refLabel = methodRef?.toString() ?: fieldRef?.toString() ?: "unknown"
        allGuards.add(
            NonPinnedGuard(
                branchIndex = idx,
                direction = direction,
                forced = forced,
                methodRef = methodRef,
                fieldRef = fieldRef,
                mendelFlagId = mendelId,
                summary = "idx=$idx,dir=$direction,op=${branch.opcode},prev=$prevOpName,target=$target,anchor=$anchorOffset..$anchorEnd,ref=$refLabel,flag=$mendelId"
            )
        )
    }

    // Priority 1: unique verified assistant.mobile.user Mendel boolean flag reader.
    // Overriding the flag reader itself fixes BOTH history filter creation and end-of-Pinned-page.
    val mendelCandidates = allGuards.filter { it.mendelFlagId != null && it.methodRef != null }
        .distinctBy { it.methodRef.toString() }
    if (mendelCandidates.size == 1) {
        val chosen = mendelCandidates.single()
        val ref = checkNotNull(chosen.methodRef)
        val flagId = checkNotNull(chosen.mendelFlagId)
        val flagClass = findClass(ref.definingClass)
        if (flagClass != null && overrideMendelBooleanFlag(mutableMethodsOf(flagClass), ref, flagId, chosen.forced)) {
            VersionHookRegistry.logHook(
                HookId.GEMINI_TASK_HISTORY,
                "nonpinned",
                "overrode Mendel flag $flagId at $ref -> ${chosen.forced} (${chosen.direction})"
            )
            return
        }
    }

    // Priority 2: unique non-JDK boolean method or field read in BOTH history (near anchor)
    // and another method in owner (e.g. caller / filter creation).
    fun isAppRef(ownerType: String): Boolean =
        !ownerType.startsWith("Ljava/") && !ownerType.startsWith("Ljavax/") &&
            !ownerType.startsWith("Landroid/") && !ownerType.startsWith("Lkotlin/") &&
            !ownerType.startsWith("Landroidx/")

    val otherOwnerMethods = ownerMethods.filter { it.implementation != null && it.toString() != history.toString() }
    val sharedGuards = allGuards.filter { guard ->
        val m = guard.methodRef
        val f = guard.fieldRef
        when {
            m != null && m.parameterTypes.isEmpty() && isAppRef(m.definingClass) ->
                otherOwnerMethods.any { om ->
                    om.instructions.any { ins ->
                        ins.opcode in invokeOps && ((ins as? ReferenceInstruction)?.reference as? MethodReference)?.toString() == m.toString()
                    }
                }
            f != null && f.type == "Z" && isAppRef(f.definingClass) ->
                otherOwnerMethods.any { om ->
                    om.instructions.any { ins ->
                        ins.opcode == Opcode.IGET_BOOLEAN && ((ins as? ReferenceInstruction)?.reference as? FieldReference)?.toString() == f.toString()
                    }
                }
            else -> false
        }
    }.distinctBy { it.methodRef?.toString() ?: it.fieldRef?.toString() }

    if (sharedGuards.size == 1) {
        val chosen = sharedGuards.single()
        var patched = 0
        for (method in ownerMethods) {
            if (method.implementation == null) continue
            val insns = method.instructions.toList()
            for (i in insns.indices) {
                val ins = insns[i]
                if (chosen.methodRef != null && ins.opcode == Opcode.MOVE_RESULT && ins is OneRegisterInstruction && ins.registerA <= 15) {
                    val prev = insns.getOrNull(i - 1)
                    val ref = (prev as? ReferenceInstruction)?.reference as? MethodReference
                    if (prev != null && prev.opcode in invokeOps && ref?.toString() == chosen.methodRef.toString()) {
                        method.replaceInstruction(i, "const/4 v${ins.registerA}, ${chosen.forced}")
                        patched++
                    }
                } else if (chosen.fieldRef != null && ins.opcode == Opcode.IGET_BOOLEAN && ins is OneRegisterInstruction) {
                    val ref = (ins as? ReferenceInstruction)?.reference as? FieldReference
                    if (ref?.toString() == chosen.fieldRef.toString()) {
                        method.replaceInstruction(i, "const/16 v${ins.registerA}, ${chosen.forced}")
                        patched++
                    }
                }
            }
        }
        if (patched > 0) {
            VersionHookRegistry.logHook(
                HookId.GEMINI_TASK_HISTORY,
                "nonpinned",
                "forced $patched shared read(s) of ${chosen.methodRef ?: chosen.fieldRef} -> ${chosen.forced} in $ownerType"
            )
            return
        }
    }

    // Never force an unverified MOVE_RESULT (e.g., isEmpty()/equals()). Log diagnostics so the next build pinpoints it.
    VersionHookRegistry.logHook(
        HookId.GEMINI_TASK_HISTORY,
        "nonpinned",
        "no safe unique flag matched (guards=${allGuards.size}, mendel=${mendelCandidates.size}, shared=${sharedGuards.size}, caller=${caller.name})"
    )
    for (g in allGuards.take(10)) {
        VersionHookRegistry.logHook(HookId.GEMINI_TASK_HISTORY, "nonpinned-diag", g.summary)
    }
    // Also list any assistant.mobile.user Mendel flag getters called in caller/owner (read-only).
    val callerFlags = mutableSetOf<String>()
    for (method in ownerMethods) {
        if (method.implementation == null) continue
        for (ins in method.instructions) {
            if (ins.opcode !in invokeOps) continue
            val ref = (ins as? ReferenceInstruction)?.reference as? MethodReference ?: continue
            if (ref.returnType != "Z") continue
            val flagId = findMendelFlagId(ref, findClass)
            if (flagId != null) {
                callerFlags.add("${method.name}:$flagId@$ref")
            }
        }
    }
    if (callerFlags.isNotEmpty()) {
        VersionHookRegistry.logHook(
            HookId.GEMINI_TASK_HISTORY,
            "nonpinned-flags",
            callerFlags.take(12).joinToString("; ")
        )
    }
}

private fun findMendelFlagId(ref: MethodReference, findClass: (String) -> ClassDef?): String? {
    val cls = findClass(ref.definingClass) ?: return null
    val method = cls.methods.firstOrNull {
        it.name == ref.name &&
            it.parameterTypes.map(CharSequence::toString) == ref.parameterTypes.map(CharSequence::toString) &&
            it.returnType == ref.returnType
    } ?: return null
    val insns = method.implementation?.instructions?.toList().orEmpty()
    val hasNamespace = insns.any {
        ((it as? ReferenceInstruction)?.reference as? StringReference)?.string == MOBILE_USER_NAMESPACE
    }
    if (!hasNamespace) return null
    val ids = insns.mapNotNull {
        ((it as? ReferenceInstruction)?.reference as? StringReference)?.string
    }.filter { MENDEL_FLAG_ID.matches(it) }.distinct()
    return ids.singleOrNull()
}

private fun overrideMendelBooleanFlag(
    ownerMethods: Collection<MutableMethod>,
    ref: MethodReference,
    flagId: String,
    forced: String
): Boolean {
    val method = ownerMethods.firstOrNull {
        it.implementation != null &&
            it.name == ref.name &&
            it.parameterTypes.map(CharSequence::toString) == ref.parameterTypes.map(CharSequence::toString) &&
            it.returnType == ref.returnType
    } ?: return false
    val insns = method.instructions.toList()
    val flagIndex = insns.indexOfFirst {
        ((it as? ReferenceInstruction)?.reference as? StringReference)?.string == flagId
    }
    if (flagIndex < 0) return false
    val flag = insns[flagIndex] as? OneRegisterInstruction ?: return false
    val lookupIndex = (flagIndex + 1..minOf(insns.lastIndex, flagIndex + 2)).firstOrNull { index ->
        val lookup = (insns[index] as? ReferenceInstruction)?.reference as? MethodReference
        val args = insns[index] as? FiveRegisterInstruction
        lookup?.parameterTypes?.map(CharSequence::toString) == listOf("Ljava/lang/String;", "Ljava/lang/String;") &&
            args?.registerCount == 3 && args.registerE == flag.registerA
    } ?: return false
    val lookup = (insns[lookupIndex] as ReferenceInstruction).reference as MethodReference
    val nsReg = (insns[lookupIndex] as FiveRegisterInstruction).registerD
    val hasNs = insns.subList(maxOf(0, flagIndex - 26), lookupIndex).any {
        it is OneRegisterInstruction && it.registerA == nsReg &&
            ((it as? ReferenceInstruction)?.reference as? StringReference)?.string == MOBILE_USER_NAMESPACE
    }
    if (!hasNs) return false
    val flagValue = insns.getOrNull(lookupIndex + 1) as? OneRegisterInstruction ?: return false
    val read = insns.getOrNull(lookupIndex + 2) as? FiveRegisterInstruction ?: return false
    val getter = (read as? ReferenceInstruction)?.reference as? MethodReference ?: return false
    val result = insns.getOrNull(lookupIndex + 3) as? OneRegisterInstruction ?: return false
    if (insns[lookupIndex + 1].opcode != Opcode.MOVE_RESULT_OBJECT || read.registerCount != 1 ||
        read.registerC != flagValue.registerA || getter.definingClass != lookup.returnType ||
        getter.parameterTypes.isNotEmpty() || getter.returnType != "Z" ||
        insns[lookupIndex + 3].opcode != Opcode.MOVE_RESULT
    ) return false
    val literal = if (result.registerA <= 15) "const/4" else "const/16"
    method.replaceInstruction(lookupIndex + 3, "$literal v${result.registerA}, $forced")
    return true
}

private fun String.binaryClassName() = removePrefix("L").removeSuffix(";").replace('/', '.')
