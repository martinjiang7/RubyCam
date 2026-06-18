package com.example.rubycam

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StorageWarningPreviewTest {

    @Test
    fun previewStorageWarning_showsBannerOnScreen() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.showStorageWarningPreview()
            }
            onView(withId(R.id.storageWarningBanner)).check(matches(isDisplayed()))
            Thread.sleep(8_000)
        }
    }
}
