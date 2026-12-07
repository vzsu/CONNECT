package dev.connect.app

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The share target must never become a way for other apps to exfiltrate CONNECT's own files. */
class SharedUrisTest {
    private val own = "dev.connect.app"

    @Test fun `content URIs from other apps are accepted`() {
        assertTrue(SharedUris.accept("content", "com.android.providers.media.documents", own))
        assertTrue(SharedUris.accept("content", "com.google.android.apps.photos.contentprovider", own))
    }

    @Test fun `file URIs are refused`() {
        assertFalse(SharedUris.accept("file", null, own))
        assertFalse(SharedUris.accept("file", "", own))
    }

    @Test fun `our own providers are refused`() {
        assertFalse(SharedUris.accept("content", "dev.connect.app.androidx-startup", own))
        assertFalse(SharedUris.accept("content", "dev.connect.app.resources.AndroidContextProvider", own))
    }

    @Test fun `anything else is refused`() {
        assertFalse(SharedUris.accept("http", "example.com", own))
        assertFalse(SharedUris.accept(null, null, own))
        assertFalse(SharedUris.accept("content", null, own))
    }
}
