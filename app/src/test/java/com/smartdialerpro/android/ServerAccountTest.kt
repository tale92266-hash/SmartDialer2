package com.smartdialerpro.android

import com.smartdialerpro.android.data.ServerApi
import com.smartdialerpro.android.data.ServerErrorKind
import com.smartdialerpro.android.data.ServerException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ServerAccountTest {

    @Test
    fun loginSuccessParsesSession() {
        val json = JSONObject(
            """{"success":true,"status":"ACTIVE","session_id":"abc123","session_version":2,"device_id":"dev-1"}"""
        )
        val result = ServerApi.parseLoginResponse(200, json, "fallback")
        assertEquals("abc123", result.sessionId)
        assertEquals("dev-1", result.deviceId)
    }

    @Test
    fun loginErrorsMapToKinds() {
        fun kindFor(code: Int, body: String): ServerErrorKind {
            try {
                ServerApi.parseLoginResponse(code, JSONObject(body), "fallback")
                fail("expected ServerException")
            } catch (e: ServerException) {
                return e.kind
            }
            throw AssertionError("unreachable")
        }
        assertEquals(
            ServerErrorKind.INVALID_CREDENTIALS,
            kindFor(401, """{"success":false,"message":"Invalid credentials"}""")
        )
        assertEquals(
            ServerErrorKind.USER_NOT_FOUND,
            kindFor(404, """{"success":false,"message":"User not found"}""")
        )
        assertEquals(
            ServerErrorKind.SUSPENDED,
            kindFor(403, """{"success":false,"message":"Account not active: SUSPENDED"}""")
        )
        assertEquals(
            ServerErrorKind.SERVER,
            kindFor(500, """{"success":false,"message":"Firebase is offline."}""")
        )
    }

    @Test
    fun validateParsesStatusAndSession() {
        val active = ServerApi.parseValidateResponse(
            200,
            JSONObject("""{"success":true,"status":"ACTIVE","session_valid":true,"device_valid":true}""")
        )
        assertEquals("ACTIVE", active.status)
        assertTrue(active.sessionValid)

        val revoked = ServerApi.parseValidateResponse(
            200,
            JSONObject("""{"success":true,"status":"REVOKED","session_valid":false,"device_valid":false}""")
        )
        assertEquals("REVOKED", revoked.status)
        assertFalse(revoked.sessionValid)
    }

    @Test
    fun commandsParseInOrder() {
        val commands = ServerApi.parseCommandsResponse(
            200,
            JSONObject(
                """{"success":true,"commands":[
                    {"id":"c1","type":"SHOW_MESSAGE","payload":"Hello","delivered":true},
                    {"id":"c2","type":"LOGOUT_NOW","payload":"","delivered":true}
                ]}"""
            )
        )
        assertEquals(2, commands.size)
        assertEquals("SHOW_MESSAGE", commands[0].type)
        assertEquals("Hello", commands[0].payload)
        assertEquals("LOGOUT_NOW", commands[1].type)
    }

    @Test
    fun emptyCommandsParse() {
        val commands = ServerApi.parseCommandsResponse(
            200,
            JSONObject("""{"success":true,"commands":[]}""")
        )
        assertTrue(commands.isEmpty())
    }
}
