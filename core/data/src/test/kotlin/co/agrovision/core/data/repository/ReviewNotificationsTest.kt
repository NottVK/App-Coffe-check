package co.agrovision.core.data.repository

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import co.agrovision.core.model.port.SettingsRepository
import co.agrovision.core.model.settings.UserPreferences
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReviewNotificationsTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val settings = mockk<SettingsRepository>()
    private val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val notifications = ReviewNotifications(context, settings)

    @Before
    fun setUp() {
        manager.cancelAll()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        coEvery { settings.current() } returns UserPreferences.DEFAULT.copy(notificationsEnabled = true)
    }

    @Test
    fun `publica con canal propio y reemplaza solo la misma solicitud`() = runTest {
        notifications.publish("solicitud-1")
        notifications.publish("solicitud-1")
        notifications.publish("solicitud-2")
        assertEquals(2, shadowOf(manager).allNotifications.size)
        assertNotNull(manager.getNotificationChannel("review_responses"))
    }

    @Test
    fun `no publica con la preferencia apagada`() = runTest {
        coEvery { settings.current() } returns UserPreferences.DEFAULT.copy(notificationsEnabled = false)
        notifications.publish("solicitud-1")
        assertEquals(0, shadowOf(manager).allNotifications.size)
    }

    @Test
    fun `no publica sin permiso`() = runTest {
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifications.publish("solicitud-1")
        assertEquals(0, shadowOf(manager).allNotifications.size)
    }
}
