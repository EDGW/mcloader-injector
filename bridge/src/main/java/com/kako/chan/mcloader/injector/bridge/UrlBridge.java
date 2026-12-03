package com.kako.chan.mcloader.injector.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.net.Proxy;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Network entry points visible to installer and isolated processor class loaders. */
public final class UrlBridge {
    private static final int DEFAULT_CONNECT_TIMEOUT_MS = 10_000;
    private static final int DEFAULT_READ_TIMEOUT_MS = 30_000;
    private static volatile Configuration configuration;

    private UrlBridge() {}

    /** Publishes a single longest-prefix-first forwarding table with default runtime settings. */
    public static void install(String[] from, String[] to) {
        install(
                new String[] {"default"},
                new boolean[] {false},
                new String[][] {from},
                new String[][] {to},
                DEFAULT_CONNECT_TIMEOUT_MS,
                DEFAULT_READ_TIMEOUT_MS,
                null);
    }

    /** Publishes the ordered multi-source configuration already validated by the agent. */
    public static void install(
            String[] sourceIds,
            boolean[] originalFlags,
            String[][] from,
            String[][] to,
            int connectTimeoutMs,
            int readTimeoutMs,
            Path tempDir) {
        Source[] sources = new Source[sourceIds.length];
        for (int i = 0; i < sourceIds.length; i++) {
            if (originalFlags[i]) {
                sources[i] = new Source(sourceIds[i], true, new String[0], new String[0]);
            } else {
                sources[i] = new Source(sourceIds[i], false, from[i].clone(), to[i].clone());
            }
        }
        configuration = new Configuration(sources, connectTimeoutMs, readTimeoutMs, tempDir);
    }

    public static URLConnection openConnection(URL url) throws IOException {
        if (url == null) throw new NullPointerException();
        return open(url, false, null);
    }

    public static URLConnection openConnection(URL url, Proxy proxy) throws IOException {
        if (url == null) throw new NullPointerException();
        if (proxy == null) throw new IllegalArgumentException("proxy can not be null");
        return open(url, true, proxy);
    }

    public static InputStream openStream(URL url) throws IOException {
        return openConnection(url).getInputStream();
    }

    private static URLConnection open(URL url, boolean hasExplicitProxy, Proxy proxy) throws IOException {
        String protocol = url.getProtocol();
        if (!"http".equals(protocol) && !"https".equals(protocol)) {
            return openNative(url, hasExplicitProxy, proxy);
        }
        Configuration current = configuration;
        if (current == null) {
            return openNative(url, hasExplicitProxy, proxy);
        }
        String value = url.toExternalForm();
        List<FallbackSession.Candidate> candidates = resolveCandidates(url, value, current.sources);
        if (!InjectorLog.isEventsEnabled()) {
            if (candidates.isEmpty()) {
                return openNative(url, hasExplicitProxy, proxy);
            }
            if (candidates.size() == 1) {
                FallbackSession.Candidate only = candidates.get(0);
                if (!only.externalForm.equals(value)) {
                    InjectorLog.rewrite(url, only.url);
                }
                return openNative(only.url, hasExplicitProxy, proxy);
            }
        } else if (candidates.isEmpty()) {
            candidates = Collections.singletonList(new FallbackSession.Candidate("direct", url, value));
        }
        FallbackSession session = new FallbackSession(
                url,
                value,
                hasExplicitProxy,
                proxy,
                Collections.unmodifiableList(candidates),
                current.connectTimeoutMs,
                current.readTimeoutMs,
                current.tempDir);
        if ("https".equals(protocol)) {
            return new FallbackHttpsURLConnection(url, session);
        }
        return new FallbackHttpURLConnection(url, session);
    }

    private static List<FallbackSession.Candidate> resolveCandidates(URL url, String value, Source[] sources)
            throws IOException {
        List<FallbackSession.Candidate> candidates = new ArrayList<>(sources.length);
        for (Source source : sources) {
            URL candidateUrl = null;
            String candidateForm = null;
            if (source.original) {
                candidateUrl = url;
                candidateForm = value;
            } else {
                for (int j = 0; j < source.from.length; j++) {
                    if (value.startsWith(source.from[j])) {
                        if (source.from[j].equals(source.to[j])) {
                            candidateUrl = url;
                            candidateForm = value;
                        } else {
                            candidateForm = source.to[j] + value.substring(source.from[j].length());
                            candidateUrl = new URL(candidateForm);
                            candidateForm = candidateUrl.toExternalForm();
                        }
                        break;
                    }
                }
            }
            if (candidateUrl != null && !containsExternalForm(candidates, candidateForm)) {
                candidates.add(new FallbackSession.Candidate(source.id, candidateUrl, candidateForm));
            }
        }
        return candidates;
    }

    private static boolean containsExternalForm(List<FallbackSession.Candidate> candidates, String externalForm) {
        for (int i = 0; i < candidates.size(); i++) {
            if (candidates.get(i).externalForm.equals(externalForm)) {
                return true;
            }
        }
        return false;
    }

    private static URLConnection openNative(URL url, boolean hasExplicitProxy, Proxy proxy) throws IOException {
        return hasExplicitProxy ? url.openConnection(proxy) : url.openConnection();
    }

    private static final class Configuration {
        final Source[] sources;
        final int connectTimeoutMs;
        final int readTimeoutMs;
        final Path tempDir;

        Configuration(Source[] sources, int connectTimeoutMs, int readTimeoutMs, Path tempDir) {
            this.sources = sources;
            this.connectTimeoutMs = connectTimeoutMs;
            this.readTimeoutMs = readTimeoutMs;
            this.tempDir = tempDir;
        }
    }

    private static final class Source {
        final String id;
        final boolean original;
        final String[] from;
        final String[] to;

        Source(String id, boolean original, String[] from, String[] to) {
            this.id = id;
            this.original = original;
            this.from = from;
            this.to = to;
        }
    }
}
