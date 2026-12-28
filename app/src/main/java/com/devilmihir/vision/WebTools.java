package com.devilmihir.vision;

import android.content.Context;
import android.text.Html;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Internet + browser access for Vision's AI.
 *
 * - When the Colab core is online, page reads and searches go through the
 *   Colab notebook's /browse endpoint, which uses the Obscura headless browser
 *   (the open-source browser built for AI agents) to render JavaScript pages
 *   and return clean text.
 * - If Colab is offline, Vision falls back to direct HTTPS requests and
 *   DuckDuckGo Lite so internet access never depends on Colab.
 */
public final class WebTools {
    private static final String UA =
            "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36";
    private static final Pattern LITE_LINK = Pattern.compile(
            "(?is)<a[^>]*class=['\"]result-link['\"][^>]*href=['\"]([^'\"]+)['\"][^>]*>(.*?)</a>"
                    + "|<a[^>]*href=['\"]([^'\"]+)['\"][^>]*class=['\"]result-link['\"][^>]*>(.*?)</a>");
    private static final Pattern LITE_SNIPPET = Pattern.compile(
            "(?is)<td[^>]*class=['\"]result-snippet['\"][^>]*>(.*?)</td>");
    private static final Pattern HREF_ATTR = Pattern.compile("(?is)href=['\"]([^'\"]+)['\"]");
    private static final Pattern TAG = Pattern.compile("(?s)<[^>]+>");

    private WebTools() {}

    public static String search(Prefs prefs, String query) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return "No search query was given.";
        // 1) Preferred: Colab core's Obscura-backed browse endpoint.
        try {
            JSONObject body = new JSONObject();
            body.put("mode", "search");
            body.put("query", q);
            String colab = callColabBrowse(prefs, body);
            if (colab != null && !colab.trim().isEmpty()) {
                return truncate(colab.trim(), 4200);
            }
        } catch (Throwable ignored) {}
        // 2) Fallback: direct internet search (DuckDuckGo Lite).
        try {
            String text = directSearch(q);
            if (text != null && !text.trim().isEmpty()) return truncate(text.trim(), 4200);
            return "No web results found for: " + q;
        } catch (Throwable t) {
            return "Web search failed: " + shortErr(t);
        }
    }

    public static String fetchPage(Prefs prefs, String rawUrl) {
        String url = normalizeUrl(rawUrl);
        if (url == null) return "That is not a valid http/https URL.";
        // 1) Preferred: Obscura renders the page on the Colab core.
        try {
            JSONObject body = new JSONObject();
            body.put("mode", "fetch");
            body.put("url", url);
            String colab = callColabBrowse(prefs, body);
            if (colab != null && !colab.trim().isEmpty()) {
                return truncate(colab.trim(), 9000);
            }
        } catch (Throwable ignored) {}
        // 2) Fallback: direct HTTP fetch + readable text extraction.
        try {
            String html = httpGet(url, 12000, 500000);
            String text = readableText(html);
            if (text.trim().isEmpty()) return "The page had no readable text.";
            return truncate(text.trim(), 6000);
        } catch (Throwable t) {
            return "Could not open page: " + shortErr(t);
        }
    }

    private static String callColabBrowse(Prefs prefs, JSONObject body) {
        if (prefs == null) return null;
        String chatUrl = prefs.getDiscoveredUrl();
        String key = prefs.getDiscoveredKey();
        if (!"ready".equalsIgnoreCase(prefs.getDiscoveredStatus())
                || chatUrl.isEmpty() || key.isEmpty()) return null;
        String browseUrl = deriveBrowseUrl(chatUrl);
        if (browseUrl == null) return null;
        HttpURLConnection conn = null;
        try {
            URL u = new URL(browseUrl);
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(18000);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Authorization", "Bearer " + key);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "Vision/1.2");
            conn.setDoOutput(true);
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload);
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            String raw = readAll(conn.getInputStream(), 400000);
            JSONObject root = new JSONObject(raw);
            if (!root.optBoolean("ok", true)) return null;
            String text = root.optString("text", "");
            if (text == null || text.trim().isEmpty()) {
                JSONArray results = root.optJSONArray("results");
                if (results != null) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < results.length(); i++) {
                        JSONObject r = results.optJSONObject(i);
                        if (r == null) continue;
                        if (sb.length() > 0) sb.append("\n\n");
                        sb.append(i + 1).append(". ").append(r.optString("title", ""));
                        String sn = r.optString("snippet", "");
                        if (!sn.isEmpty()) sb.append("\n   ").append(sn);
                        String link = r.optString("url", "");
                        if (!link.isEmpty()) sb.append("\n   ").append(link);
                    }
                    text = sb.toString();
                }
            }
            return text;
        } catch (Throwable t) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String deriveBrowseUrl(String chatUrl) {
        try {
            URL u = new URL(chatUrl);
            String path = u.getPath() == null ? "" : u.getPath();
            String basePath = "";
            int idx = path.indexOf("/v1/");
            if (idx >= 0) {
                basePath = path.substring(0, idx);
            } else if (path.endsWith("/v1")) {
                basePath = path.substring(0, path.length() - 3);
            }
            int port = u.getPort();
            String portPart = port > 0 ? ":" + port : "";
            return u.getProtocol() + "://" + u.getHost() + portPart + basePath + "/browse";
        } catch (Throwable t) {
            return null;
        }
    }

    static String normalizeUrl(String raw) {
        if (raw == null) return null;
        String u = raw.trim();
        if (u.isEmpty()) return null;
        u = u.replaceAll("(?i)\\s+dot\\s+", ".");
        u = u.replaceAll("(?i)\\s+slash\\s+", "/");
        u = u.replaceAll("\\s+", "");
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            if (!u.contains(".")) return null;
            u = "https://" + u;
        }
        try {
            URL parsed = new URL(u);
            String proto = parsed.getProtocol().toLowerCase(Locale.ROOT);
            if (!proto.equals("http") && !proto.equals("https")) return null;
            if (parsed.getHost() == null || parsed.getHost().isEmpty()) return null;
            return u;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String directSearch(String query) throws Exception {
        String url = "https://lite.duckduckgo.com/lite/?q=" + URLEncoder.encode(query, "UTF-8");
        String html = httpGet(url, 7000, 250000);
        List<String> titles = new ArrayList<>();
        List<String> links = new ArrayList<>();
        Matcher lm = LITE_LINK.matcher(html);
        while (lm.find() && titles.size() < 6) {
            String href = lm.group(1) != null ? lm.group(1) : lm.group(3);
            String titleHtml = lm.group(2) != null ? lm.group(2) : lm.group(4);
            titles.add(cleanInline(titleHtml));
            links.add(resolveDdgLink(htmlDecode(href)));
        }
        List<String> snippets = new ArrayList<>();
        Matcher sm = LITE_SNIPPET.matcher(html);
        while (sm.find() && snippets.size() < 10) {
            snippets.add(cleanInline(sm.group(1)));
        }
        if (titles.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < titles.size(); i++) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(i + 1).append(". ").append(titles.get(i));
            if (i < snippets.size() && !snippets.get(i).isEmpty()) {
                sb.append("\n   ").append(snippets.get(i));
            }
            if (i < links.size() && !links.get(i).isEmpty()) {
                sb.append("\n   ").append(links.get(i));
            }
        }
        return sb.toString();
    }

    private static String resolveDdgLink(String href) {
        try {
            if (href == null) return "";
            if (href.startsWith("//")) href = "https:" + href;
            int q = href.indexOf("uddg=");
            if (q >= 0) {
                String enc = href.substring(q + 5);
                int amp = enc.indexOf('&');
                if (amp >= 0) enc = enc.substring(0, amp);
                return URLDecoder.decode(enc, "UTF-8");
            }
            return href;
        } catch (Throwable t) {
            return href == null ? "" : href;
        }
    }

    private static String httpGet(String url, int connectMs, int readMs) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL u = new URL(url);
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.8");
            conn.setRequestProperty("Accept-Language", "en-IN,en;q=0.9,hi;q=0.8");
            conn.setRequestProperty("Accept-Encoding", "identity");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new Exception("HTTP " + code);
            }
            return readAll(conn.getInputStream(), 500000);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readableText(String html) {
        if (html == null) return "";
        String s = html;
        s = s.replaceAll("(?is)<script[^>]*>.*?</script>", " ");
        s = s.replaceAll("(?is)<style[^>]*>.*?</style>", " ");
        s = s.replaceAll("(?is)<noscript[^>]*>.*?</noscript>", " ");
        s = s.replaceAll("(?is)<svg[^>]*>.*?</svg>", " ");
        s = s.replaceAll("(?is)<(header|footer|nav|aside|form)[^>]*>.*?</\\1>", " ");
        s = s.replaceAll("(?is)<!--.*?-->", " ");
        s = s.replaceAll("(?i)<(?:br|/p|/div|/li|/h[1-6]|/tr|/article|/section)[^>]*>", "\n");
        s = TAG.matcher(s).replaceAll(" ");
        s = htmlDecode(s);
        s = s.replace('\u00A0', ' ');
        s = s.replaceAll("[ \\t\\x0B\\f\\r]+", " ");
        s = s.replaceAll("\\n\\s*\\n+", "\n\n");
        s = s.replaceAll("(?m)^\\s+", "");
        return s.trim();
    }

    private static String cleanInline(String html) {
        if (html == null) return "";
        return htmlDecode(TAG.matcher(html).replaceAll(" ")).replaceAll("\\s+", " ").trim();
    }

    private static String htmlDecode(String s) {
        if (s == null) return "";
        try {
            return Html.fromHtml(s, Html.FROM_HTML_MODE_LEGACY).toString();
        } catch (Throwable t) {
            return s;
        }
    }

    private static String readAll(InputStream in, int maxBytes) throws Exception {
        if (in == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            char[] buf = new char[4096];
            int n;
            int total = 0;
            while ((n = br.read(buf)) > 0) {
                sb.append(buf, 0, n);
                total += n;
                if (total >= maxBytes) break;
            }
        }
        return sb.toString();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String t = s.replaceAll("[ \\t]+", " ").trim();
        if (t.length() <= max) return t;
        return t.substring(0, max).trim() + "\n…";
    }

    private static String shortErr(Throwable t) {
        String m = t == null ? null : t.getMessage();
        if (m == null || m.trim().isEmpty()) m = t == null ? "unknown error" : t.getClass().getSimpleName();
        return m.length() > 120 ? m.substring(0, 120) : m;
    }
}
