package com.kako.chan.mcloader.injector.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ProtocolException;
import java.net.URL;
import java.security.Permission;
import java.security.Principal;
import java.security.cert.Certificate;
import java.util.List;
import java.util.Map;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocketFactory;

/** Deferred HTTPS connection wrapper backed by {@link FallbackSession}, preserving {@link HttpsURLConnection} casts. */
final class FallbackHttpsURLConnection extends HttpsURLConnection {
    private final FallbackSession session;

    FallbackHttpsURLConnection(URL originalUrl, FallbackSession session) {
        super(originalUrl);
        this.session = session;
        session.initDefaults(super.getUseCaches());
    }

    @Override
    public URL getURL() {
        return session.getURL();
    }

    @Override
    public void connect() throws IOException {
        session.connect();
        this.connected = true;
    }

    @Override
    public void disconnect() {
        session.disconnect();
        this.connected = false;
    }

    @Override
    public boolean usingProxy() {
        return session.usingProxy();
    }

    @Override
    public Permission getPermission() throws IOException {
        return session.getPermission(super.getPermission());
    }

    @Override
    public void setRequestMethod(String method) throws ProtocolException {
        session.setRequestMethod(method);
        this.method = method;
    }

    @Override
    public String getRequestMethod() {
        return session.getRequestMethod();
    }

    @Override
    public void setInstanceFollowRedirects(boolean followRedirects) {
        session.setInstanceFollowRedirects(followRedirects);
        this.instanceFollowRedirects = followRedirects;
    }

    @Override
    public boolean getInstanceFollowRedirects() {
        return session.getInstanceFollowRedirects();
    }

    @Override
    public void setConnectTimeout(int timeout) {
        session.setConnectTimeout(timeout);
    }

    @Override
    public int getConnectTimeout() {
        return session.getConnectTimeout();
    }

    @Override
    public void setReadTimeout(int timeout) {
        session.setReadTimeout(timeout);
    }

    @Override
    public int getReadTimeout() {
        return session.getReadTimeout();
    }

    @Override
    public void setDoInput(boolean doinput) {
        session.setDoInput(doinput);
        this.doInput = doinput;
    }

    @Override
    public boolean getDoInput() {
        return session.getDoInput();
    }

    @Override
    public void setDoOutput(boolean dooutput) {
        session.setDoOutput(dooutput);
        this.doOutput = dooutput;
    }

    @Override
    public boolean getDoOutput() {
        return session.getDoOutput();
    }

    @Override
    public void setUseCaches(boolean usecaches) {
        session.setUseCaches(usecaches);
        this.useCaches = usecaches;
    }

    @Override
    public boolean getUseCaches() {
        return session.getUseCaches();
    }

    @Override
    public void setIfModifiedSince(long ifmodifiedsince) {
        session.setIfModifiedSince(ifmodifiedsince);
        this.ifModifiedSince = ifmodifiedsince;
    }

    @Override
    public long getIfModifiedSince() {
        return session.getIfModifiedSince();
    }

    @Override
    public void setAllowUserInteraction(boolean allowuserinteraction) {
        session.setAllowUserInteraction(allowuserinteraction);
        this.allowUserInteraction = allowuserinteraction;
    }

    @Override
    public boolean getAllowUserInteraction() {
        return session.getAllowUserInteraction();
    }

    @Override
    public void setFixedLengthStreamingMode(int contentLength) {
        session.setFixedLengthStreamingMode(contentLength);
    }

    @Override
    public void setFixedLengthStreamingMode(long contentLength) {
        session.setFixedLengthStreamingMode(contentLength);
    }

    @Override
    public void setChunkedStreamingMode(int chunklen) {
        session.setChunkedStreamingMode(chunklen);
    }

    @Override
    public void setRequestProperty(String key, String value) {
        session.setRequestProperty(key, value);
    }

    @Override
    public void addRequestProperty(String key, String value) {
        session.addRequestProperty(key, value);
    }

    @Override
    public String getRequestProperty(String key) {
        return session.getRequestProperty(key);
    }

    @Override
    public Map<String, List<String>> getRequestProperties() {
        return session.getRequestProperties();
    }

    @Override
    public int getResponseCode() throws IOException {
        int code = session.getResponseCode();
        this.connected = true;
        this.responseCode = code;
        return code;
    }

    @Override
    public String getResponseMessage() throws IOException {
        String msg = session.getResponseMessage();
        this.connected = true;
        this.responseMessage = msg;
        return msg;
    }

    @Override
    public InputStream getInputStream() throws IOException {
        InputStream in = session.getInputStream();
        this.connected = true;
        return in;
    }

    @Override
    public OutputStream getOutputStream() throws IOException {
        OutputStream out = session.getOutputStream();
        this.connected = true;
        return out;
    }

    @Override
    public InputStream getErrorStream() {
        return session.getErrorStream();
    }

    @Override
    public String getHeaderField(String name) {
        String value = session.getHeaderField(name);
        this.connected = session.isConnected();
        return value;
    }

    @Override
    public String getHeaderField(int n) {
        String value = session.getHeaderField(n);
        this.connected = session.isConnected();
        return value;
    }

    @Override
    public String getHeaderFieldKey(int n) {
        String key = session.getHeaderFieldKey(n);
        this.connected = session.isConnected();
        return key;
    }

    @Override
    public Map<String, List<String>> getHeaderFields() {
        Map<String, List<String>> fields = session.getHeaderFields();
        this.connected = session.isConnected();
        return fields;
    }

    @Override
    public int getHeaderFieldInt(String name, int defaultValue) {
        int value = session.getHeaderFieldInt(name, defaultValue);
        this.connected = session.isConnected();
        return value;
    }

    @Override
    public long getHeaderFieldLong(String name, long defaultValue) {
        long value = session.getHeaderFieldLong(name, defaultValue);
        this.connected = session.isConnected();
        return value;
    }

    @Override
    public long getHeaderFieldDate(String name, long defaultValue) {
        long value = session.getHeaderFieldDate(name, defaultValue);
        this.connected = session.isConnected();
        return value;
    }

    @Override
    public int getContentLength() {
        int value = session.getContentLength();
        this.connected = session.isConnected();
        return value;
    }

    @Override
    public long getContentLengthLong() {
        long value = session.getContentLengthLong();
        this.connected = session.isConnected();
        return value;
    }

    @Override
    public String getContentType() {
        String value = session.getContentType();
        this.connected = session.isConnected();
        return value;
    }

    @Override
    public String getContentEncoding() {
        String value = session.getContentEncoding();
        this.connected = session.isConnected();
        return value;
    }

    @Override
    public long getExpiration() {
        long value = session.getExpiration();
        this.connected = session.isConnected();
        return value;
    }

    @Override
    public long getDate() {
        long value = session.getDate();
        this.connected = session.isConnected();
        return value;
    }

    @Override
    public long getLastModified() {
        long value = session.getLastModified();
        this.connected = session.isConnected();
        return value;
    }

    @Override
    public void setSSLSocketFactory(SSLSocketFactory sf) {
        session.setSSLSocketFactory(sf);
    }

    @Override
    public SSLSocketFactory getSSLSocketFactory() {
        return session.getSSLSocketFactory();
    }

    @Override
    public void setHostnameVerifier(HostnameVerifier v) {
        session.setHostnameVerifier(v);
    }

    @Override
    public HostnameVerifier getHostnameVerifier() {
        return session.getHostnameVerifier();
    }

    @Override
    public String getCipherSuite() {
        return session.getCipherSuite();
    }

    @Override
    public Certificate[] getLocalCertificates() {
        return session.getLocalCertificates();
    }

    @Override
    public Certificate[] getServerCertificates() throws SSLPeerUnverifiedException {
        return session.getServerCertificates();
    }

    @Override
    public Principal getPeerPrincipal() throws SSLPeerUnverifiedException {
        return session.getPeerPrincipal();
    }

    @Override
    public Principal getLocalPrincipal() {
        return session.getLocalPrincipal();
    }

    @Override
    public String toString() {
        return getClass().getName() + ":" + getURL();
    }
}
