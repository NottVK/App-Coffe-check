package co.agrovision.core.database

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import co.agrovision.core.database.entity.ReviewRequestEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReviewNotificationEventTest {
    @Test
    fun solo_las_respuestas_nuevas_o_modificadas_generan_aviso() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, AgroVisionDatabase::class.java).build()
        try {
            val dao = database.reviewDao()
            dao.insertRequest(
                ReviewRequestEntity(
                    id = "local", captureId = null, cropType = "CAFE", plantOrgan = "HOJA",
                    noteText = null, noteAudioPath = null, latitude = null, longitude = null,
                    locationAccuracyM = null, createdAt = 1L, status = "SUBMITTED",
                    resolutionType = null, resolvedPestId = null, agronomistResponse = null,
                    resolvedAt = null, resolutionRead = false, syncState = "SYNCED",
                    syncAttempts = 0, lastSyncError = null, nextAttemptAt = null, serverId = "remote",
                ),
            )
            assertNull(dao.mergeStatusWithNotification("remote", "ASSIGNED", null, null, null, null).notificationRequestId)
            val first = dao.mergeStatusWithNotification("remote", "RESOLVED", "CONFIRMED", "roya", "Respuesta", 2L)
            assertEquals("local", first.notificationRequestId)
            assertEquals(1, first.updated)
            dao.markResolutionRead("local")
            assertNull(dao.mergeStatusWithNotification("remote", "RESOLVED", "CONFIRMED", "roya", "Respuesta", 2L).notificationRequestId)
            assertEquals(true, dao.findByLocalOrServerId("local")?.resolutionRead)
            assertEquals("local", dao.mergeStatusWithNotification("remote", "RESOLVED", "CONFIRMED", "roya", "Corrección", 3L).notificationRequestId)
            assertEquals(false, dao.findByLocalOrServerId("local")?.resolutionRead)
            assertNull(dao.mergeStatusWithNotification("desconocida", "RESOLVED", "CONFIRMED", "roya", "Respuesta", 2L).notificationRequestId)
        } finally {
            database.close()
        }
    }
}
