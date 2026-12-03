package com.kako.chan.mcloader.injector.bridge;

import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import javax.net.ssl.HttpsURLConnection;
import org.junit.Test;
import static org.junit.Assert.*;

/** Observable URL, fast-path, deduplication, and connection type semantics of UrlBridge. */
public class UrlBridgeTest {
    @Test public void longestPrefixPreservesSuffixAndOriginalUrl() throws Exception {
        UrlBridge.install(new String[] {"https://origin.invalid/nested/", "https://origin.invalid/"},
                new String[] {"https://mirror.invalid/specific/", "https://mirror.invalid/general/"});
        URL source = new URL("https://origin.invalid/nested/file.jar?q=one%20two#entry");
        URLConnection result = UrlBridge.openConnection(source);
        assertTrue(result instanceof HttpsURLConnection);
        assertFalse(result instanceof FallbackHttpsURLConnection);
        assertEquals("https://mirror.invalid/specific/file.jar?q=one%20two#entry", result.getURL().toExternalForm());
        assertEquals("https://origin.invalid/nested/file.jar?q=one%20two#entry", source.toExternalForm());
    }

    @Test public void mappingIsSinglePass() throws Exception {
        UrlBridge.install(new String[] {"http://first.invalid/", "http://second.invalid/"},
                new String[] {"http://second.invalid/", "http://third.invalid/"});
        URLConnection conn = UrlBridge.openConnection(new URL("http://first.invalid/item"));
        assertFalse(conn instanceof FallbackHttpURLConnection);
        assertEquals("http://second.invalid/item", conn.getURL().toExternalForm());
    }

    @Test public void identityAndUnmatchedUrlsKeepTheirObjects() throws Exception {
        UrlBridge.install(new String[] {"http://same.invalid/"}, new String[] {"http://same.invalid/"});
        URL identity = new URL("http://same.invalid/file");
        URL unmatched = new URL("http://other.invalid/file");
        URL local = new URL("file:/tmp/local.jar");
        URL resource = new URL("jar:file:/tmp/local.jar!/entry");
        assertSame(identity, UrlBridge.openConnection(identity).getURL());
        assertSame(unmatched, UrlBridge.openConnection(unmatched).getURL());
        assertSame(local, UrlBridge.openConnection(local).getURL());
        assertSame(resource, UrlBridge.openConnection(resource).getURL());
    }

    @Test public void installationDoesNotRetainMutableCallerArrays() throws Exception {
        String[] from = {"http://origin.invalid/"};
        String[] to = {"http://mirror.invalid/"};
        UrlBridge.install(from, to);
        from[0] = "http://different.invalid/";
        to[0] = "http://different.invalid/";
        assertEquals("http://mirror.invalid/item", UrlBridge.openConnection(new URL("http://origin.invalid/item"))
                .getURL().toExternalForm());
    }

    @Test public void nullUrlAndNullProxyPreserveJdkExceptions() throws Exception {
        UrlBridge.install(new String[] {"http://origin.invalid/"}, new String[] {"http://mirror.invalid/"});
        URL valid = new URL("http://origin.invalid/item");
        assertThrows(NullPointerException.class, () -> UrlBridge.openConnection(null));
        assertThrows(NullPointerException.class, () -> UrlBridge.openConnection(null, null));
        assertThrows(IllegalArgumentException.class, () -> UrlBridge.openConnection(valid, null));
    }

    @Test public void deduplicationAndWrapperTypeSelection() throws Exception {
        UrlBridge.install(
                new String[] {"m1", "m2", "official"},
                new boolean[] {false, false, true},
                new String[][] {
                        {"https://origin.invalid/", "http://same.invalid/"},
                        {"https://origin.invalid/", "http://same.invalid/"},
                        {}
                },
                new String[][] {
                        {"https://mirror.invalid/", "http://same.invalid/"},
                        {"https://mirror.invalid/", "http://same.invalid/"},
                        {}
                },
                10_000,
                30_000,
                null);

        // Two candidates after deduplicating m1 & m2 -> FallbackHttpsURLConnection for https:// original URL
        URL httpsUrl = new URL("https://origin.invalid/lib.jar");
        URLConnection httpsConn = UrlBridge.openConnection(httpsUrl);
        assertTrue(httpsConn instanceof HttpsURLConnection);
        assertTrue(httpsConn instanceof FallbackHttpsURLConnection);
        assertEquals("https://mirror.invalid/lib.jar", httpsConn.getURL().toExternalForm());
        assertEquals("https://origin.invalid/lib.jar", httpsUrl.toExternalForm());

        // Identity mapping + official original deduplicates to 1 candidate -> native fast path!
        URL sameUrl = new URL("http://same.invalid/lib.jar");
        URLConnection sameConn = UrlBridge.openConnection(sameUrl);
        assertFalse(sameConn instanceof FallbackHttpURLConnection);
        assertSame(sameUrl, sameConn.getURL());

        // URL unmatched by m1/m2 only matches official -> 1 candidate -> native fast path!
        URL onlyOfficial = new URL("http://unlisted.invalid/lib.jar");
        URLConnection unlistedConn = UrlBridge.openConnection(onlyOfficial);
        assertFalse(unlistedConn instanceof FallbackHttpURLConnection);
        assertSame(onlyOfficial, unlistedConn.getURL());
    }
}
