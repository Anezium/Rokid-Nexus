package com.anezium.rokidbus.glasses.page

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import com.anezium.rokidbus.glasses.session.IconRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class HubIconSourceTest {
    private val context = RuntimeEnvironment.getApplication()
    private val packages = shadowOf(context.packageManager)

    private fun install(packageName: String, color: Int) {
        packages.installPackage(PackageInfo().apply {
            this.packageName = packageName
            applicationInfo = ApplicationInfo().apply { this.packageName = packageName }
        })
        packages.setApplicationIcon(packageName, ColorDrawable(color))
    }

    @Test
    fun `cached icons are independently mutable for every caller`() {
        val packageName = "test.hubicon.isolation"
        install(packageName, Color.RED)
        val first = HubIconSource.drawable(context, IconRef.Native(packageName, 1)) as ColorDrawable
        val second = HubIconSource.drawable(context, IconRef.Native(packageName, 1)) as ColorDrawable
        assertNotSame(first, second)
        first.bounds = Rect(0, 0, 10, 10)
        first.color = Color.BLUE
        val third = HubIconSource.drawable(context, IconRef.Native(packageName, 1)) as ColorDrawable
        assertTrue(second.bounds.isEmpty)
        assertEquals(Color.RED, second.color)
        assertEquals(Color.RED, third.color)
    }

    @Test
    fun `a new package version resolves the new icon`() {
        val packageName = "test.hubicon.update"
        install(packageName, Color.RED)
        val old = HubIconSource.drawable(context, IconRef.Native(packageName, 1)) as ColorDrawable
        assertEquals(Color.RED, old.color)
        install(packageName, Color.BLUE)
        val updated = HubIconSource.drawable(context, IconRef.Native(packageName, 2)) as ColorDrawable
        assertEquals(Color.BLUE, updated.color)
        val sameVersion = HubIconSource.drawable(context, IconRef.Native(packageName, 1)) as ColorDrawable
        assertEquals(Color.RED, sameVersion.color)
    }

    @Test
    fun `native icons are evicted least recently used first`() {
        val packageNames = (0..HubIconSource.MAX_NATIVE_ICONS).map { "test.hubicon.lru$it" }
        packageNames.forEachIndexed { index, name -> install(name, if (index == 0) Color.RED else Color.GREEN) }
        packageNames.take(HubIconSource.MAX_NATIVE_ICONS).forEach { name ->
            val icon = HubIconSource.drawable(context, IconRef.Native(name, 1)) as ColorDrawable
            assertEquals(if (name == packageNames[0]) Color.RED else Color.GREEN, icon.color)
        }
        HubIconSource.drawable(context, IconRef.Native(packageNames[0], 1))
        HubIconSource.drawable(context, IconRef.Native(packageNames[HubIconSource.MAX_NATIVE_ICONS], 1))

        install(packageNames[1], Color.BLUE)
        val reloaded = HubIconSource.drawable(context, IconRef.Native(packageNames[1], 1)) as ColorDrawable
        assertEquals(Color.BLUE, reloaded.color)

        install(packageNames[0], Color.MAGENTA)
        val cached = HubIconSource.drawable(context, IconRef.Native(packageNames[0], 1)) as ColorDrawable
        assertEquals(Color.RED, cached.color)
    }
}
