package org.fossify.messages.helpers

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import java.util.Locale

internal fun isSafeContentUriComponents(
    scheme: String?,
    authority: String?,
    path: String?,
    encodedPath: String?,
    ownPackageName: String,
    providerPackageName: String?,
    allowOwnProvider: Boolean,
): Boolean {
    if (scheme != ContentResolver.SCHEME_CONTENT) return false
    if (authority.isNullOrBlank()) return false

    val normalizedPath = path.orEmpty()
    val normalizedEncodedPath = encodedPath.orEmpty().lowercase(Locale.ROOT)
    if (
        normalizedPath.contains('\u0000') ||
        normalizedPath.contains("..") ||
        normalizedEncodedPath.contains("%2e%2e") ||
        normalizedEncodedPath.contains("%00") ||
        normalizedPath.startsWith("/data/data/") ||
        normalizedPath.startsWith("/data/user/") ||
        normalizedPath.startsWith("/data/user_de/")
    ) {
        return false
    }

    if (!allowOwnProvider) {
        if (providerPackageName == ownPackageName) return false
        if (authority == ownPackageName || authority.startsWith("$ownPackageName.")) return false
    }

    return true
}

fun Context.isSafeContentUri(uri: Uri, allowOwnProvider: Boolean = false): Boolean {
    val scheme = uri.scheme
    val authority = uri.authority
    val path = uri.path
    if (scheme != ContentResolver.SCHEME_CONTENT || authority.isNullOrBlank()) return false
    if (path != null && (path.contains("..") || path.contains('\u0000'))) return false

    val providerPackageName = if (allowOwnProvider) {
        null
    } else {
        try {
            packageManager.resolveContentProvider(authority, 0)?.packageName
        } catch (_: SecurityException) {
            null
        }
    }

    return isSafeContentUriComponents(
        scheme = scheme,
        authority = authority,
        path = path,
        encodedPath = uri.encodedPath,
        ownPackageName = packageName,
        providerPackageName = providerPackageName,
        allowOwnProvider = allowOwnProvider,
    )
}
