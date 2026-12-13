/*
 * Copyright 2026 wchill.
 *
 * See the included NOTICE file for GPLv3 section 7 terms.
 */

package app.morphe.patches.reddit.customclients.infinity.api

import app.morphe.patcher.util.getReference
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NativeRedditLookupsPatchTest {

    @Test
    fun releasesTheExchangePermitWhenTheNativeCallServerThrows() {
        val callServer = ImmutableMethod("Lkz0;", "a", listOf(ImmutableMethodParameter("Lak5;", null, null)),
            "Las5;", AccessFlags.PUBLIC.value or AccessFlags.FINAL.value, null, null, null)
        val native = ImmutableMethod("Lkz0;", "patchedditCallServer_a_0", callServer.parameters, "Las5;",
            AccessFlags.PRIVATE.value or AccessFlags.FINAL.value, null, null, null)

        val wrapper = callServerWrapper(callServer, native, "Lak5;",
            exchangeField = "Lak5;->d:Lkl;", requestField = "Lak5;->e:Lp7;", callField = "Lak5;->a:Lwj5;")

        val instructions = wrapper.implementation!!.instructions.toList()
        val nativeCall = instructions.indexOfFirst {
            it.getReference<MethodReference>()?.name == native.name
        }
        val handler = instructions.indexOfFirst { it.opcode == Opcode.MOVE_EXCEPTION }
        val offsets = instructions.runningFold(0) { offset, instruction -> offset + instruction.codeUnits }

        val tryBlock = wrapper.implementation!!.tryBlocks.single()
        val catchAll = tryBlock.exceptionHandlers.single()
        assertNull(catchAll.exceptionType)
        assertEquals(offsets[nativeCall], tryBlock.startCodeAddress)
        assertEquals(offsets[nativeCall + 2], tryBlock.startCodeAddress + tryBlock.codeUnitCount)
        assertEquals(offsets[handler], catchAll.handlerCodeAddress)
    }
}
