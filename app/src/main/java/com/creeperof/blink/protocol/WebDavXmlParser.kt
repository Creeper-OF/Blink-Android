package com.creeperof.blink.protocol

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Parses WebDAV 207 Multi-Status XML returned by Windows Blink ShareServer.cpp.
 */
object WebDavXmlParser {

    fun parsePropfindResponse(xml: String, requestedPath: String): List<WebDavEntry> {
        if (xml.isBlank()) return emptyList()

        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }
        val doc = factory.newDocumentBuilder()
            .parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))

        val normalizedRequested = normalizeDavPath(requestedPath)
        val responses = doc.getElementsByTagNameNS("*", "response")
        val entries = mutableListOf<WebDavEntry>()

        for (i in 0 until responses.length) {
            val respEl = responses.item(i) as? Element ?: continue
            val rawHref = findFirstChildText(respEl, "href")?.trim().orEmpty()
            if (rawHref.isEmpty()) continue

            val decodedPath = extractDecodedDavPath(rawHref)
            val normalizedItemPath = normalizeDavPath(decodedPath)

            // Skip the directory itself returned as the first entry in Depth: 1 PROPFIND
            if (normalizedItemPath == normalizedRequested) continue

            val propEl = findFirstDescendant(respEl, "prop")
            val displayName = propEl?.let { findFirstChildText(it, "displayname") }?.trim().orEmpty()
            val resourceTypeEl = propEl?.let { findFirstDescendant(it, "resourcetype") }
            val isCollection = resourceTypeEl != null &&
                findFirstDescendant(resourceTypeEl, "collection") != null
            val isDir = isCollection || rawHref.endsWith("/")

            val sizeBytes = if (isDir) {
                0L
            } else {
                propEl?.let { findFirstChildText(it, "getcontentlength") }
                    ?.trim()
                    ?.toLongOrNull()
                    ?.coerceAtLeast(0L)
                    ?: 0L
            }

            val fallbackName = normalizedItemPath.trimEnd('/').substringAfterLast('/')
            val finalName = displayName.ifEmpty { fallbackName }
            if (finalName.isEmpty()) continue

            val rawMod = propEl?.let { findFirstChildText(it, "getlastmodified") }?.trim().orEmpty()
            val lastModMs = parseHttpDateMillis(rawMod)
            entries += WebDavEntry(
                name = finalName,
                remotePath = normalizedItemPath,
                isDirectory = isDir,
                sizeBytes = sizeBytes,
                lastModified = lastModMs
            )
        }

        return entries.sortedWith(
            compareByDescending<WebDavEntry> { it.isDirectory }
                .thenBy { it.name.lowercase() }
        )
    }

    internal fun extractDecodedDavPath(href: String): String {
        val rawPath = if (href.startsWith("http://") || href.startsWith("https://")) {
            runCatching { URI(href).rawPath }.getOrNull() ?: href
        } else {
            href
        }
        val decoded = runCatching {
            URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(rawPath)
        return decoded
    }

    fun normalizeDavPath(path: String): String {
        val trimmed = path.trim()
        val withoutPrefix = when {
            trimmed == "/dav" || trimmed == "/dav/" -> "/"
            trimmed.startsWith("/dav/") -> trimmed.removePrefix("/dav")
            trimmed.startsWith("/") -> trimmed
            else -> "/$trimmed"
        }
        val collapsed = withoutPrefix.replace(Regex("/+"), "/")
        return if (collapsed.length > 1 && collapsed.endsWith("/")) {
            collapsed.dropLast(1)
        } else {
            collapsed.ifEmpty { "/" }
        }
    }

    private fun findFirstChildText(parent: Element, localName: String): String? {
        return findFirstDescendant(parent, localName)?.textContent
    }

    private fun findFirstDescendant(parent: Element, localName: String): Element? {
        val nodes = parent.getElementsByTagNameNS("*", localName)
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node.nodeType == Node.ELEMENT_NODE) return node as Element
        }
        return null
    }

    internal fun parseHttpDateMillis(raw: String): Long {
        if (raw.isBlank()) return 0L
        val patterns = listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEE, dd MMM yyyy HH:mm:ss 'GMT'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        )
        for (pattern in patterns) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                }.parse(raw)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return 0L
    }
}
