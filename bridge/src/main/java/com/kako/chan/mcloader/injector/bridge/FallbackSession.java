package com.kako.chan.mcloader.injector.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ProtocolException;
import java.net.Proxy;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.Path;
import java.security.Permission;
import java.security.Principal;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocketFactory;

/**
 * Shared state machine for deferred multi-source candidate attempts, internal redirect following,
 * and mid-stream body failover. Used identically by HTTP and HTTPS connection wrappers.
 */
final class FallbackSession {
    static final int MAX_REDIRECTS = 10;

    static final class Candidate {
        final String id;
        final URL url;
        final String externalForm;

        Candidate(String id, URL url, String externalForm) {
            this.id = id;
            this.url = url;
            this.externalForm = externalForm;
        }
    }

    private static final class Header {
        final String key;
        final String value;

        Header(String key, String value) {
            this.key = key;
            this.value = value;
        }
    }

    private final URL originalUrl;
    private final String originalExternalForm;
    private final boolean hasExplicitProxy;
    private final Proxy proxy;
    private final List<Candidate> candidates;
    private final int defaultConnectTimeoutMs;
    private final int defaultReadTimeoutMs;
    private final Path tempDir;

    private String method = "GET";
    private int connectTimeout;
    private int readTimeout;
    private boolean doInput = true;
    private boolean doOutput;
    private boolean useCaches = true;
    private long ifModifiedSince;
    private boolean allowUserInteraction = URLConnection.getDefaultAllowUserInteraction();
    private boolean instanceFollowRedirects = HttpURLConnection.getFollowRedirects();
    private int fixedContentLength = -1;
    private long fixedContentLengthLong = -1L;
    private int chunkLength = -1;
    private final List<Header> headers = new ArrayList<>();

    private SSLSocketFactory customSslSocketFactory;
    private HostnameVerifier customHostnameVerifier;

    private boolean connected;
    private HttpURLConnection delegate;
    private int activeIndex = -1;
    private InputStream cachedInputStream;
    private SpillBuffer.SpillStream activeSpill;
    private final List<IOException> priorFailures = new ArrayList<>();
    private String lastFailedSource;
    private String lastReason;

    FallbackSession(
            URL originalUrl,
            String originalExternalForm,
            boolean hasExplicitProxy,
            Proxy proxy,
            List<Candidate> candidates,
            int defaultConnectTimeoutMs,
            int defaultReadTimeoutMs,
            Path tempDir) {
        this.originalUrl = originalUrl;
        this.originalExternalForm = originalExternalForm;
        this.hasExplicitProxy = hasExplicitProxy;
        this.proxy = proxy;
        this.candidates = candidates;
        this.defaultConnectTimeoutMs = defaultConnectTimeoutMs;
        this.defaultReadTimeoutMs = defaultReadTimeoutMs;
        this.tempDir = tempDir;
    }

    synchronized void initDefaults(boolean defaultUseCaches) {
        this.useCaches = defaultUseCaches;
    }

    synchronized boolean isConnected() {
        return connected;
    }

    synchronized URL getURL() {
        return delegate != null ? delegate.getURL() : candidates.get(0).url;
    }

    synchronized boolean usingProxy() {
        if (delegate != null) return delegate.usingProxy();
        return hasExplicitProxy && proxy != Proxy.NO_PROXY;
    }

    synchronized Permission getPermission(Permission fallbackPermission) throws IOException {
        return delegate != null ? delegate.getPermission() : fallbackPermission;
    }

    synchronized void setRequestMethod(String value) throws ProtocolException {
        if (connected) {
            throw new ProtocolException("Can't reset method: already connected");
        }
        if (value == null) {
            throw new NullPointerException();
        }
        switch (value) {
            case "GET":
            case "POST":
            case "HEAD":
            case "OPTIONS":
            case "PUT":
            case "DELETE":
            case "TRACE":
                this.method = value;
                return;
            default:
                throw new ProtocolException("Invalid HTTP method: " + value);
        }
    }

    synchronized String getRequestMethod() {
        return delegate != null ? delegate.getRequestMethod() : method;
    }

    synchronized void setInstanceFollowRedirects(boolean followRedirects) {
        this.instanceFollowRedirects = followRedirects;
    }

    synchronized boolean getInstanceFollowRedirects() {
        return instanceFollowRedirects;
    }

    synchronized void setConnectTimeout(int timeout) {
        if (timeout < 0) {
            throw new IllegalArgumentException("timeout can not be negative");
        }
        this.connectTimeout = timeout;
        if (delegate != null) {
            delegate.setConnectTimeout(timeout);
        }
    }

    synchronized int getConnectTimeout() {
        return connectTimeout;
    }

    synchronized void setReadTimeout(int timeout) {
        if (timeout < 0) {
            throw new IllegalArgumentException("timeout can not be negative");
        }
        this.readTimeout = timeout;
        if (delegate != null) {
            delegate.setReadTimeout(timeout);
        }
    }

    synchronized int getReadTimeout() {
        return readTimeout;
    }

    synchronized void setDoInput(boolean value) {
        checkNotConnected();
        this.doInput = value;
    }

    synchronized boolean getDoInput() {
        return doInput;
    }

    synchronized void setDoOutput(boolean value) {
        checkNotConnected();
        this.doOutput = value;
    }

    synchronized boolean getDoOutput() {
        return doOutput;
    }

    synchronized void setUseCaches(boolean value) {
        checkNotConnected();
        this.useCaches = value;
    }

    synchronized boolean getUseCaches() {
        return useCaches;
    }

    synchronized void setIfModifiedSince(long value) {
        checkNotConnected();
        this.ifModifiedSince = value;
    }

    synchronized long getIfModifiedSince() {
        return delegate != null ? delegate.getIfModifiedSince() : ifModifiedSince;
    }

    synchronized void setAllowUserInteraction(boolean value) {
        checkNotConnected();
        this.allowUserInteraction = value;
    }

    synchronized boolean getAllowUserInteraction() {
        return allowUserInteraction;
    }

    synchronized void setFixedLengthStreamingMode(int contentLength) {
        checkNotConnected();
        if (chunkLength != -1) {
            throw new IllegalStateException("Chunked encoding streaming mode set");
        }
        if (contentLength < 0) {
            throw new IllegalArgumentException("invalid content length");
        }
        this.fixedContentLength = contentLength;
        this.fixedContentLengthLong = contentLength;
    }

    synchronized void setFixedLengthStreamingMode(long contentLength) {
        checkNotConnected();
        if (chunkLength != -1) {
            throw new IllegalStateException("Chunked encoding streaming mode set");
        }
        if (contentLength < 0) {
            throw new IllegalArgumentException("invalid content length");
        }
        this.fixedContentLengthLong = contentLength;
        this.fixedContentLength = contentLength <= Integer.MAX_VALUE ? (int) contentLength : -1;
    }

    synchronized void setChunkedStreamingMode(int chunklen) {
        checkNotConnected();
        if (fixedContentLength != -1 || fixedContentLengthLong != -1L) {
            throw new IllegalStateException("Fixed length streaming mode set");
        }
        this.chunkLength = chunklen <= 0 ? 4096 : chunklen;
    }

    synchronized void setRequestProperty(String key, String value) {
        checkNotConnected();
        if (key == null) {
            throw new NullPointerException("key is null");
        }
        Iterator<Header> it = headers.iterator();
        while (it.hasNext()) {
            if (it.next().key.equalsIgnoreCase(key)) {
                it.remove();
            }
        }
        if (value != null) {
            headers.add(new Header(key, value));
        }
    }

    synchronized void addRequestProperty(String key, String value) {
        checkNotConnected();
        if (key == null) {
            throw new NullPointerException("key is null");
        }
        if (value != null) {
            headers.add(new Header(key, value));
        }
    }

    synchronized String getRequestProperty(String key) {
        checkNotConnected();
        if (key == null) return null;
        for (int i = headers.size() - 1; i >= 0; i--) {
            Header h = headers.get(i);
            if (h.key.equalsIgnoreCase(key)) {
                return h.value;
            }
        }
        return null;
    }

    synchronized Map<String, List<String>> getRequestProperties() {
        checkNotConnected();
        if (headers.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> canonicalKeys = new HashMap<>();
        Map<String, List<String>> grouped = new LinkedHashMap<>();
        for (Header h : headers) {
            String lower = h.key.toLowerCase(Locale.ROOT);
            String canonical = canonicalKeys.get(lower);
            if (canonical == null) {
                canonical = h.key;
                canonicalKeys.put(lower, canonical);
                grouped.put(canonical, new ArrayList<String>());
            }
            grouped.get(canonical).add(h.value);
        }
        Map<String, List<String>> result = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : grouped.entrySet()) {
            result.put(entry.getKey(), Collections.unmodifiableList(entry.getValue()));
        }
        return Collections.unmodifiableMap(result);
    }

    synchronized void setSSLSocketFactory(SSLSocketFactory factory) {
        if (factory == null) {
            throw new IllegalArgumentException("no SSLSocketFactory specified");
        }
        this.customSslSocketFactory = factory;
        if (delegate instanceof HttpsURLConnection) {
            ((HttpsURLConnection) delegate).setSSLSocketFactory(factory);
        }
    }

    synchronized SSLSocketFactory getSSLSocketFactory() {
        if (delegate instanceof HttpsURLConnection) {
            return ((HttpsURLConnection) delegate).getSSLSocketFactory();
        }
        return customSslSocketFactory != null
                ? customSslSocketFactory
                : HttpsURLConnection.getDefaultSSLSocketFactory();
    }

    synchronized void setHostnameVerifier(HostnameVerifier verifier) {
        if (verifier == null) {
            throw new IllegalArgumentException("no HostnameVerifier specified");
        }
        this.customHostnameVerifier = verifier;
        if (delegate instanceof HttpsURLConnection) {
            ((HttpsURLConnection) delegate).setHostnameVerifier(verifier);
        }
    }

    synchronized HostnameVerifier getHostnameVerifier() {
        if (delegate instanceof HttpsURLConnection) {
            return ((HttpsURLConnection) delegate).getHostnameVerifier();
        }
        return customHostnameVerifier != null
                ? customHostnameVerifier
                : HttpsURLConnection.getDefaultHostnameVerifier();
    }

    synchronized String getCipherSuite() {
        if (!connected || delegate == null) {
            throw new IllegalStateException("connection not yet open");
        }
        if (delegate instanceof HttpsURLConnection) {
            return ((HttpsURLConnection) delegate).getCipherSuite();
        }
        throw new IllegalStateException("Not an HTTPS connection");
    }

    synchronized Certificate[] getLocalCertificates() {
        if (!connected || delegate == null) {
            throw new IllegalStateException("connection not yet open");
        }
        if (delegate instanceof HttpsURLConnection) {
            return ((HttpsURLConnection) delegate).getLocalCertificates();
        }
        return null;
    }

    synchronized Certificate[] getServerCertificates() throws SSLPeerUnverifiedException {
        if (!connected || delegate == null) {
            throw new IllegalStateException("connection not yet open");
        }
        if (delegate instanceof HttpsURLConnection) {
            return ((HttpsURLConnection) delegate).getServerCertificates();
        }
        throw new SSLPeerUnverifiedException("Not an HTTPS connection");
    }

    synchronized Principal getPeerPrincipal() throws SSLPeerUnverifiedException {
        if (!connected || delegate == null) {
            throw new IllegalStateException("connection not yet open");
        }
        if (delegate instanceof HttpsURLConnection) {
            return ((HttpsURLConnection) delegate).getPeerPrincipal();
        }
        throw new SSLPeerUnverifiedException("Not an HTTPS connection");
    }

    synchronized Principal getLocalPrincipal() {
        if (!connected || delegate == null) {
            throw new IllegalStateException("connection not yet open");
        }
        if (delegate instanceof HttpsURLConnection) {
            return ((HttpsURLConnection) delegate).getLocalPrincipal();
        }
        return null;
    }

    synchronized void connect() throws IOException {
        HttpURLConnection conn = ensureConnected();
        if (!canFallback()) {
            conn.connect();
        }
    }

    synchronized void disconnect() {
        if (activeSpill != null) {
            activeSpill.dispose();
            activeSpill = null;
        }
        if (delegate != null) {
            delegate.disconnect();
        }
    }

    synchronized int getResponseCode() throws IOException {
        return ensureConnected().getResponseCode();
    }

    synchronized String getResponseMessage() throws IOException {
        return ensureConnected().getResponseMessage();
    }

    synchronized OutputStream getOutputStream() throws IOException {
        if (!doOutput) {
            throw new ProtocolException("cannot write to a URLConnection if doOutput=false - call setDoOutput(true)");
        }
        return ensureConnected().getOutputStream();
    }

    synchronized InputStream getErrorStream() {
        return delegate != null ? delegate.getErrorStream() : null;
    }

    synchronized String getHeaderField(String name) {
        try {
            return ensureConnected().getHeaderField(name);
        } catch (IOException ignored) {
            return null;
        }
    }

    synchronized String getHeaderField(int n) {
        try {
            return ensureConnected().getHeaderField(n);
        } catch (IOException ignored) {
            return null;
        }
    }

    synchronized String getHeaderFieldKey(int n) {
        try {
            return ensureConnected().getHeaderFieldKey(n);
        } catch (IOException ignored) {
            return null;
        }
    }

    synchronized Map<String, List<String>> getHeaderFields() {
        try {
            return ensureConnected().getHeaderFields();
        } catch (IOException ignored) {
            return Collections.emptyMap();
        }
    }

    synchronized int getHeaderFieldInt(String name, int defaultValue) {
        try {
            return ensureConnected().getHeaderFieldInt(name, defaultValue);
        } catch (IOException ignored) {
            return defaultValue;
        }
    }

    synchronized long getHeaderFieldLong(String name, long defaultValue) {
        try {
            return ensureConnected().getHeaderFieldLong(name, defaultValue);
        } catch (IOException ignored) {
            return defaultValue;
        }
    }

    synchronized long getHeaderFieldDate(String name, long defaultValue) {
        try {
            return ensureConnected().getHeaderFieldDate(name, defaultValue);
        } catch (IOException ignored) {
            return defaultValue;
        }
    }

    synchronized int getContentLength() {
        try {
            return ensureConnected().getContentLength();
        } catch (IOException ignored) {
            return -1;
        }
    }

    synchronized long getContentLengthLong() {
        try {
            return ensureConnected().getContentLengthLong();
        } catch (IOException ignored) {
            return -1L;
        }
    }

    synchronized String getContentType() {
        try {
            return ensureConnected().getContentType();
        } catch (IOException ignored) {
            return null;
        }
    }

    synchronized String getContentEncoding() {
        try {
            return ensureConnected().getContentEncoding();
        } catch (IOException ignored) {
            return null;
        }
    }

    synchronized long getExpiration() {
        try {
            return ensureConnected().getExpiration();
        } catch (IOException ignored) {
            return 0L;
        }
    }

    synchronized long getDate() {
        try {
            return ensureConnected().getDate();
        } catch (IOException ignored) {
            return 0L;
        }
    }

    synchronized long getLastModified() {
        try {
            return ensureConnected().getLastModified();
        } catch (IOException ignored) {
            return 0L;
        }
    }

    synchronized InputStream getInputStream() throws IOException {
        ensureConnected();
        if (cachedInputStream != null) {
            return cachedInputStream;
        }
        if (!canFallback() || "HEAD".equals(method)) {
            cachedInputStream = openTerminalInputStream();
            return cachedInputStream;
        }
        while (activeIndex < candidates.size() - 1) {
            int failedIndex = activeIndex;
            Candidate current = candidates.get(failedIndex);
            int status = delegate.getResponseCode();
            if (status < 200 || status >= 300) {
                cachedInputStream = openTerminalInputStream();
                return cachedInputStream;
            }
            try {
                SpillBuffer.SpillStream spilled = SpillBuffer.capture(delegate, tempDir);
                this.activeSpill = spilled;
                this.cachedInputStream = spilled;
                return cachedInputStream;
            } catch (IOException ioError) {
                closeQuietly(delegate);
                delegate = null;
                lastFailedSource = current.id;
                lastReason = ioError.getClass().getSimpleName();
                if (InjectorLog.isDebugEnabled()) {
                    InjectorLog.debug("candidate " + current.id + " body failed for "
                            + InjectorLog.address(current.url) + " (" + lastReason + ")");
                }
                priorFailures.add(new IOException(
                        "Candidate " + current.id + " (" + InjectorLog.address(current.url)
                                + ") failed mid-stream with " + lastReason, ioError));
                connectFromIndex(failedIndex + 1);
            }
        }
        cachedInputStream = openTerminalInputStream();
        return cachedInputStream;
    }

    private InputStream openTerminalInputStream() throws IOException {
        try {
            return delegate.getInputStream();
        } catch (IOException ioError) {
            attachPriorFailures(ioError);
            throw ioError;
        }
    }

    private HttpURLConnection ensureConnected() throws IOException {
        if (delegate != null) {
            return delegate;
        }
        if (!canFallback()) {
            Candidate primary = candidates.get(0);
            InjectorLog.eventDownload(primary.id, originalUrl, primary.url);
            if (!primary.externalForm.equals(originalExternalForm)) {
                InjectorLog.rewrite(originalUrl, primary.url);
            }
            HttpURLConnection conn = openHttp(primary.url);
            configureDirectConnection(conn);
            this.delegate = conn;
            this.activeIndex = 0;
            this.connected = true;
            return conn;
        }
        priorFailures.clear();
        lastFailedSource = null;
        lastReason = null;
        connectFromIndex(0);
        this.connected = true;
        return delegate;
    }

    private void connectFromIndex(int startIndex) throws IOException {
        for (int i = startIndex; i < candidates.size(); i++) {
            Candidate candidate = candidates.get(i);
            if (i == 0) {
                InjectorLog.eventDownload(candidate.id, originalUrl, candidate.url);
            } else {
                InjectorLog.eventFallback(lastFailedSource, candidate.id, originalUrl, candidate.url, lastReason);
            }
            final HttpURLConnection conn;
            final int status;
            try {
                conn = connectFollowingRedirects(candidate);
                status = conn.getResponseCode();
            } catch (IOException ioError) {
                lastFailedSource = candidate.id;
                lastReason = ioError.getClass().getSimpleName();
                if (InjectorLog.isDebugEnabled()) {
                    InjectorLog.debug("candidate " + candidate.id + " failed for "
                            + InjectorLog.address(candidate.url) + " (" + lastReason + ")");
                }
                if (i < candidates.size() - 1) {
                    priorFailures.add(new IOException(
                            "Candidate " + candidate.id + " (" + InjectorLog.address(candidate.url)
                                    + ") failed with " + lastReason, ioError));
                    continue;
                }
                attachPriorFailures(ioError);
                throw ioError;
            }
            if ((status >= 200 && status < 300) || status == HttpURLConnection.HTTP_NOT_MODIFIED) {
                this.delegate = conn;
                this.activeIndex = i;
                if (i > 0) {
                    InjectorLog.fallback(lastFailedSource, candidate.id, originalUrl, lastReason);
                }
                return;
            }
            if (i < candidates.size() - 1) {
                closeQuietly(conn);
                lastFailedSource = candidate.id;
                lastReason = "HTTP " + status;
                if (InjectorLog.isDebugEnabled()) {
                    InjectorLog.debug("candidate " + candidate.id + " failed for "
                            + InjectorLog.address(candidate.url) + " (" + lastReason + ")");
                }
                priorFailures.add(new IOException(
                        "Candidate " + candidate.id + " (" + InjectorLog.address(candidate.url)
                                + ") returned HTTP " + status));
            } else {
                if (i > 0 && InjectorLog.isDebugEnabled()) {
                    InjectorLog.debug("all candidates failed for " + InjectorLog.address(originalUrl)
                            + "; keeping final HTTP " + status + " from " + candidate.id);
                }
                this.delegate = conn;
                this.activeIndex = i;
                return;
            }
        }
    }

    private HttpURLConnection connectFollowingRedirects(Candidate candidate) throws IOException {
        if (!candidate.externalForm.equals(originalExternalForm)) {
            InjectorLog.rewrite(originalUrl, candidate.url);
        }
        URL currentUrl = candidate.url;
        boolean stripCredentials = false;
        for (int hop = 0; ; hop++) {
            if (!sameOrigin(candidate.url, currentUrl)) {
                stripCredentials = true;
            }
            HttpURLConnection conn = openHttp(currentUrl);
            int status;
            try {
                configureFallbackAttempt(conn, stripCredentials);
                status = conn.getResponseCode();
            } catch (IOException | RuntimeException failure) {
                closeQuietly(conn);
                throw failure;
            }
            if (isRedirectStatus(status)) {
                String location = conn.getHeaderField("Location");
                if (location != null && !location.trim().isEmpty()) {
                    if (hop >= MAX_REDIRECTS) {
                        closeQuietly(conn);
                        throw new ProtocolException("Server redirected too many times");
                    }
                    final URL next;
                    try {
                        next = new URL(currentUrl, location);
                    } catch (IOException malformed) {
                        closeQuietly(conn);
                        throw malformed;
                    }
                    String nextProtocol = next.getProtocol();
                    if (!"http".equals(nextProtocol) && !"https".equals(nextProtocol)) {
                        closeQuietly(conn);
                        throw new ProtocolException("Unsupported redirect protocol: " + nextProtocol);
                    }
                    closeQuietly(conn);
                    if (InjectorLog.isDebugEnabled()) {
                        InjectorLog.debug("redirect " + candidate.id + " -> " + InjectorLog.address(next)
                                + " (HTTP " + status + ")");
                    }
                    currentUrl = next;
                    continue;
                }
            }
            return conn;
        }
    }

    private void configureFallbackAttempt(HttpURLConnection conn, boolean stripCredentials) throws ProtocolException {
        conn.setRequestMethod(method);
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(connectTimeout > 0 ? connectTimeout : defaultConnectTimeoutMs);
        conn.setReadTimeout(readTimeout > 0 ? readTimeout : defaultReadTimeoutMs);
        conn.setUseCaches(useCaches);
        conn.setDoInput(doInput);
        if (ifModifiedSince != 0L) {
            conn.setIfModifiedSince(ifModifiedSince);
        }
        conn.setAllowUserInteraction(allowUserInteraction);
        applySslSettings(conn);
        applyHeaders(conn, stripCredentials);
    }

    private void configureDirectConnection(HttpURLConnection conn) throws ProtocolException {
        conn.setRequestMethod(method);
        conn.setInstanceFollowRedirects(instanceFollowRedirects);
        conn.setConnectTimeout(connectTimeout > 0 ? connectTimeout : defaultConnectTimeoutMs);
        conn.setReadTimeout(readTimeout > 0 ? readTimeout : defaultReadTimeoutMs);
        conn.setUseCaches(useCaches);
        conn.setDoInput(doInput);
        conn.setDoOutput(doOutput);
        if (ifModifiedSince != 0L) {
            conn.setIfModifiedSince(ifModifiedSince);
        }
        conn.setAllowUserInteraction(allowUserInteraction);
        if (fixedContentLengthLong >= 0L) {
            conn.setFixedLengthStreamingMode(fixedContentLengthLong);
        } else if (fixedContentLength >= 0) {
            conn.setFixedLengthStreamingMode(fixedContentLength);
        } else if (chunkLength >= 0) {
            conn.setChunkedStreamingMode(chunkLength);
        }
        applySslSettings(conn);
        applyHeaders(conn, false);
    }

    private void applySslSettings(HttpURLConnection conn) {
        if (conn instanceof HttpsURLConnection) {
            HttpsURLConnection https = (HttpsURLConnection) conn;
            if (customSslSocketFactory != null) {
                https.setSSLSocketFactory(customSslSocketFactory);
            }
            if (customHostnameVerifier != null) {
                https.setHostnameVerifier(customHostnameVerifier);
            }
        }
    }

    private void applyHeaders(HttpURLConnection conn, boolean stripCredentials) {
        if (headers.isEmpty()) return;
        Set<String> seenKeys = new HashSet<>();
        for (Header h : headers) {
            if (stripCredentials && isSensitiveHeader(h.key)) {
                continue;
            }
            String lower = h.key.toLowerCase(Locale.ROOT);
            if (seenKeys.add(lower)) {
                conn.setRequestProperty(h.key, h.value);
            } else {
                conn.addRequestProperty(h.key, h.value);
            }
        }
    }

    private HttpURLConnection openHttp(URL target) throws IOException {
        URLConnection raw = hasExplicitProxy ? target.openConnection(proxy) : target.openConnection();
        return (HttpURLConnection) raw;
    }

    private boolean canFallback() {
        return !doOutput && ("GET".equals(method) || "HEAD".equals(method));
    }

    private void checkNotConnected() {
        if (connected) {
            throw new IllegalStateException("Already connected");
        }
    }

    private void attachPriorFailures(IOException terminal) {
        if (priorFailures.isEmpty()) return;
        Throwable[] existing = terminal.getSuppressed();
        for (IOException prior : priorFailures) {
            if (prior == terminal) continue;
            boolean alreadyPresent = false;
            for (Throwable t : existing) {
                if (t == prior) {
                    alreadyPresent = true;
                    break;
                }
            }
            if (!alreadyPresent) {
                terminal.addSuppressed(prior);
            }
        }
    }

    private static boolean isRedirectStatus(int status) {
        return status == HttpURLConnection.HTTP_MOVED_PERM
                || status == HttpURLConnection.HTTP_MOVED_TEMP
                || status == HttpURLConnection.HTTP_SEE_OTHER
                || status == 307
                || status == 308;
    }

    private static boolean isSensitiveHeader(String key) {
        return "Authorization".equalsIgnoreCase(key)
                || "Proxy-Authorization".equalsIgnoreCase(key)
                || "Cookie".equalsIgnoreCase(key)
                || "Cookie2".equalsIgnoreCase(key);
    }

    private static boolean sameOrigin(URL a, URL b) {
        if (!a.getProtocol().equalsIgnoreCase(b.getProtocol())) return false;
        String hostA = a.getHost();
        String hostB = b.getHost();
        if (hostA == null || hostB == null || !hostA.equalsIgnoreCase(hostB)) return false;
        return effectivePort(a) == effectivePort(b);
    }

    private static int effectivePort(URL url) {
        int port = url.getPort();
        return port != -1 ? port : url.getDefaultPort();
    }

    static void closeQuietly(HttpURLConnection conn) {
        if (conn == null) return;
        try {
            InputStream err = conn.getErrorStream();
            if (err != null) err.close();
        } catch (Exception ignored) {
        }
        try {
            conn.disconnect();
        } catch (Exception ignored) {
        }
    }
}
