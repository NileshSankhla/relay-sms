package org.fossify.messages.helpers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UriSafetyTest {

    private val ownPkg = "in.relaysms.v2"

    @Test
    fun acceptsExternalDocumentAndMediaContentUris() {
        assertTrue(
            isSafeContentUriComponents(
                scheme = "content",
                authority = "com.android.externalstorage.documents",
                path = "/tree/primary:Download/document/primary:Download/photo.jpg",
                encodedPath = "/tree/primary%3ADownload/document/primary%3ADownload%2Fphoto.jpg",
                ownPackageName = ownPkg,
                providerPackageName = "com.android.externalstorage",
                allowOwnProvider = false,
            )
        )
        assertTrue(
            isSafeContentUriComponents(
                scheme = "content",
                authority = "mms",
                path = "/part/42",
                encodedPath = "/part/42",
                ownPackageName = ownPkg,
                providerPackageName = "com.android.providers.telephony",
                allowOwnProvider = false,
            )
        )
    }

    @Test
    fun rejectsNonContentSchemes() {
        assertFalse(
            isSafeContentUriComponents(
                scheme = "file",
                authority = "",
                path = "/data/user/0/$ownPkg/files/state.bin",
                encodedPath = "/data/user/0/$ownPkg/files/state.bin",
                ownPackageName = ownPkg,
                providerPackageName = null,
                allowOwnProvider = true,
            )
        )
        assertFalse(
            isSafeContentUriComponents(
                scheme = "android.resource",
                authority = ownPkg,
                path = "/raw/secret",
                encodedPath = "/raw/secret",
                ownPackageName = ownPkg,
                providerPackageName = ownPkg,
                allowOwnProvider = true,
            )
        )
        assertFalse(
            isSafeContentUriComponents(
                scheme = null,
                authority = "media",
                path = "/external/images/1",
                encodedPath = "/external/images/1",
                ownPackageName = ownPkg,
                providerPackageName = null,
                allowOwnProvider = true,
            )
        )
    }

    @Test
    fun rejectsBlankAuthorityTraversalAndPrivateDataPaths() {
        assertFalse(
            isSafeContentUriComponents(
                scheme = "content",
                authority = "   ",
                path = "/file",
                encodedPath = "/file",
                ownPackageName = ownPkg,
                providerPackageName = null,
                allowOwnProvider = true,
            )
        )
        assertFalse(
            isSafeContentUriComponents(
                scheme = "content",
                authority = "com.example.provider",
                path = "/files/../secret.xml",
                encodedPath = "/files/../secret.xml",
                ownPackageName = ownPkg,
                providerPackageName = "com.example",
                allowOwnProvider = false,
            )
        )
        assertFalse(
            isSafeContentUriComponents(
                scheme = "content",
                authority = "com.example.provider",
                path = "/files/ok",
                encodedPath = "/files/%2E%2E/secret.xml",
                ownPackageName = ownPkg,
                providerPackageName = "com.example",
                allowOwnProvider = false,
            )
        )
        assertFalse(
            isSafeContentUriComponents(
                scheme = "content",
                authority = "com.example.provider",
                path = "/data/data/$ownPkg/shared_prefs/relay.xml",
                encodedPath = "/data/data/$ownPkg/shared_prefs/relay.xml",
                ownPackageName = ownPkg,
                providerPackageName = "com.example",
                allowOwnProvider = false,
            )
        )
        assertFalse(
            isSafeContentUriComponents(
                scheme = "content",
                authority = "com.example.provider",
                path = "/files/a\u0000.txt",
                encodedPath = "/files/a%00.txt",
                ownPackageName = ownPkg,
                providerPackageName = "com.example",
                allowOwnProvider = false,
            )
        )
    }

    @Test
    fun enforcesOwnProviderBoundary() {
        assertFalse(
            isSafeContentUriComponents(
                scheme = "content",
                authority = "$ownPkg.provider",
                path = "/compressed/1.jpg",
                encodedPath = "/compressed/1.jpg",
                ownPackageName = ownPkg,
                providerPackageName = ownPkg,
                allowOwnProvider = false,
            )
        )
        assertFalse(
            isSafeContentUriComponents(
                scheme = "content",
                authority = "alias.provider",
                path = "/compressed/1.jpg",
                encodedPath = "/compressed/1.jpg",
                ownPackageName = ownPkg,
                providerPackageName = ownPkg,
                allowOwnProvider = false,
            )
        )
        assertTrue(
            isSafeContentUriComponents(
                scheme = "content",
                authority = "$ownPkg.provider",
                path = "/compressed/1.jpg",
                encodedPath = "/compressed/1.jpg",
                ownPackageName = ownPkg,
                providerPackageName = ownPkg,
                allowOwnProvider = true,
            )
        )
    }
}
