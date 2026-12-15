package com.campus.admin

import com.campus.auth.ApiFailure
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SpaceVersionTest {
    private fun room(version: Long) = spaceRow(JSONObject(AssetRules.spaceDefaults).apply {
        put("id", 48L)
        put("name", "一教608")
        put("latitude", 27.895403)
        put("longitude", 112.923703)
        put("coordinateSystem", "GCJ02")
        put("version", version)
    })

    @Test fun editUsesOriginalLongVersionAndCreateOmitsIt() {
        val editor = room(3000000001L).spaceEditor()
        val update = assetRequest(editor.copy(values = editor.values + ("version" to "9")))
        assertEquals("/data/spaces/48", update.path)
        assertEquals("PUT", update.method)
        assertEquals(3000000001L, update.body.getLong("version"))
        val create = assetRequest(editor.copy(action = AdminAction.CreateSpace, row = null))
        assertEquals("POST", create.method)
        assertFalse(create.body.has("version"))
    }

    @Test fun onlyStaleVersionLocksDraftAndExplicitReloadReplacesIt() {
        val editor = room(1).spaceEditor()
        val draft = editor.copy(values = editor.values + ("capacity" to "88"))
        assertFalse(draft.isVersionConflict(ApiFailure(409, "人数超限", "CAPACITY_TOO_SMALL")))
        val failure = ApiFailure(409, "版本过期", "SPACE_VERSION_CONFLICT")
        val locked = draft.copy(conflict = draft.isVersionConflict(failure))
        assertTrue(locked.conflict && locked.dirty)
        assertEquals("88", locked.values["capacity"])
        val latest = kotlinx.coroutines.runBlocking {
            assertTrue(runCatching { locked.reloadSpace { error("连接失败") } }.isFailure)
            assertEquals("88", locked.values["capacity"])
            locked.reloadSpace { id ->
                assertEquals(48L, id)
                room(2)
            }
        }
        assertFalse(latest.conflict || latest.dirty)
        assertEquals("true", latest.values["coordinateConfirmed"])
        assertEquals(2L, assetRequest(latest).body.getLong("version"))
    }
}
