package com.rimemcfly.musemultiaccountandroid

/**
 * Pure cookie-jar logic for the no-multi-profile fallback, kept free of
 * Android APIs so it can be unit-tested on the JVM.
 *
 * CookieManager.getCookie(url) only returns "name=value; name2=value2"
 * with no attributes. To restore a login we re-apply attributes per
 * cookie: no Domain attribute makes it host-only for the host it was
 * captured under (domain cookies were captured under every host they
 * applied to, so each host gets its own copy back), Path=/ + Secure
 * satisfies __Host-/__Secure- prefixes, and SameSite=None keeps
 * cross-site auth redirects working like the originals.
 */
object CookieJar {

    /** Hosts whose cookies make up an account's login. */
    val HOSTS = listOf(
        "muse.ai", "auth.muse.ai",
        "accounts.google.com", "login.microsoftonline.com",
        "appleid.apple.com", "www.facebook.com",
        "accountscenter.facebook.com", "auth.meta.com"
    )

    /** Split a getCookie() string into trimmed "name=value" pairs. */
    fun pairs(cookies: String): List<String> =
        cookies.split(";").map { it.trim() }.filter { it.contains("=") }

    /** (url, setCookieValue) pairs to restore [cookies] captured for [host]. */
    fun restoreCalls(host: String, cookies: String): List<Pair<String, String>> =
        pairs(cookies).map { pair ->
            "https://$host/" to "$pair; Path=/; Secure; SameSite=None"
        }
}
