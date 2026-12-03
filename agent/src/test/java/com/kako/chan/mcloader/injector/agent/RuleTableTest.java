package com.kako.chan.mcloader.injector.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;
import org.junit.Test;
import static org.junit.Assert.*;

/** Configuration precedence, multi-source validation, and runtime settings boundaries. */
public class RuleTableTest {
    @Test public void mergesSystemPropertiesAndIgnoresAgentArgs() {
        Properties properties = new Properties();
        properties.setProperty("mcloader.injector.table", "http://a.invalid/=>http://mirror.invalid/a/");
        properties.setProperty("mcloader.injector.rule.named", "http://a.invalid/nested/=>http://mirror.invalid/b/");
        properties.setProperty("mcloader.injector.rule", "http://b.invalid/=>http://mirror.invalid/c/");
        properties.setProperty("mcloader.injector.rules", "not a rule property");
        RuleTable result = RuleTable.parse("invalid ignored agent arguments", properties);
        assertFalse(result.multiSource);
        assertArrayEquals(new String[] {"http://a.invalid/nested/", "http://a.invalid/", "http://b.invalid/"}, result.from);
        assertArrayEquals(new String[] {"http://mirror.invalid/b/", "http://mirror.invalid/a/", "http://mirror.invalid/c/"}, result.to);
        assertEquals(10_000, result.connectTimeoutMs);
        assertEquals(30_000, result.readTimeoutMs);
        assertNull(result.tempDir);
        assertFalse(result.eventsStderr);
    }

    @Test public void agentArgumentsAreUsedWithoutSystemRules() {
        RuleTable result = RuleTable.parse("https://a.invalid/=>https://a.invalid/|http://b.invalid/=>http://c.invalid/", new Properties());
        assertFalse(result.multiSource);
        assertArrayEquals(new String[] {"https://a.invalid/", "http://b.invalid/"}, result.from);
        assertEquals(result.from[0], result.to[0]);
    }

    @Test public void rejectsDuplicateSourcesAcrossPropertyInputs() {
        Properties properties = new Properties();
        properties.setProperty("mcloader.injector.rule.1", "http://a.invalid/=>http://b.invalid/");
        properties.setProperty("mcloader.injector.rule.2", "http://a.invalid/=>http://c.invalid/");
        assertThrows(IllegalArgumentException.class, () -> RuleTable.parse(null, properties));
    }

    @Test public void rejectsMalformedRulesWithoutFallingBack() {
        for (String value : new String[] {"", "http://a.invalid/", "http://a.invalid/=>", "file:/a=>http://b.invalid/",
                "http:///a=>http://b.invalid/", "http://a.invalid/=>http://bad host/", "http://a.invalid/=>http://b.invalid/|"}) {
            Properties properties = new Properties();
            properties.setProperty("mcloader.injector.table", value);
            assertThrows(value, IllegalArgumentException.class,
                    () -> RuleTable.parse("http://valid.invalid/=>http://mirror.invalid/", properties));
        }
        assertThrows(IllegalArgumentException.class, () -> RuleTable.parse(null, new Properties()));
    }

    @Test public void parsesMultiSourceInExactDeclaredOrderAndIgnoresAgentArgs() {
        Properties firstMirror = new Properties();
        firstMirror.setProperty("mcloader.injector.sources", " bmclapi , official ");
        firstMirror.setProperty("mcloader.injector.source.bmclapi",
                "https://a.invalid/=>https://m1.invalid/a/|https://a.invalid/sub/=>https://m1.invalid/sub/");
        firstMirror.setProperty("mcloader.injector.source.official", " original ");
        RuleTable parsed = RuleTable.parse("ignored malformed agentArgs", firstMirror);
        assertTrue(parsed.multiSource);
        assertArrayEquals(new String[] {"bmclapi", "official"}, parsed.sourceIds());
        assertArrayEquals(new boolean[] {false, true}, parsed.originalFlags());
        assertArrayEquals(new String[] {"https://a.invalid/sub/", "https://a.invalid/"}, parsed.sources.get(0).from);
        assertArrayEquals(new String[] {"https://m1.invalid/sub/", "https://m1.invalid/a/"}, parsed.sources.get(0).to);

        Properties officialFirst = new Properties();
        officialFirst.setProperty("mcloader.injector.sources", "official,bmclapi");
        officialFirst.setProperty("mcloader.injector.source.bmclapi", "https://a.invalid/=>https://m1.invalid/a/");
        officialFirst.setProperty("mcloader.injector.source.official", "original");
        RuleTable reversed = RuleTable.parse(null, officialFirst);
        assertArrayEquals(new String[] {"official", "bmclapi"}, reversed.sourceIds());
        assertArrayEquals(new boolean[] {true, false}, reversed.originalFlags());

        Properties threeSourcesNonLexicographic = new Properties();
        threeSourcesNonLexicographic.setProperty("mcloader.injector.sources", "m_10.a,m-2,origin");
        threeSourcesNonLexicographic.setProperty("mcloader.injector.source.m-2", "https://a.invalid/=>https://m2.invalid/");
        threeSourcesNonLexicographic.setProperty("mcloader.injector.source.m_10.a", "https://a.invalid/=>https://m10.invalid/");
        threeSourcesNonLexicographic.setProperty("mcloader.injector.source.origin", "original");
        RuleTable ordered = RuleTable.parse(null, threeSourcesNonLexicographic);
        assertArrayEquals(new String[] {"m_10.a", "m-2", "origin"}, ordered.sourceIds());
        assertEquals("https://m10.invalid/", ordered.sources.get(0).to[0]);
        assertEquals("https://m2.invalid/", ordered.sources.get(1).to[0]);
        assertTrue(ordered.sources.get(2).original);
    }

    @Test public void rejectsInvalidMultiSourceConfigurations() {
        // Mixing legacy and multi-source properties
        for (String legacyKey : new String[] {"mcloader.injector.table", "mcloader.injector.rule", "mcloader.injector.rule.x"}) {
            Properties mixed = new Properties();
            mixed.setProperty("mcloader.injector.sources", "official");
            mixed.setProperty("mcloader.injector.source.official", "original");
            mixed.setProperty(legacyKey, "http://a.invalid/=>http://b.invalid/");
            assertThrows(legacyKey, IllegalArgumentException.class, () -> RuleTable.parse(null, mixed));
        }

        // Missing sources list when source.<id> is present
        Properties missingSources = new Properties();
        missingSources.setProperty("mcloader.injector.source.bmclapi", "http://a.invalid/=>http://b.invalid/");
        assertThrows(IllegalArgumentException.class, () -> RuleTable.parse(null, missingSources));

        // Bare mcloader.injector.source without .<id>
        Properties bareSource = new Properties();
        bareSource.setProperty("mcloader.injector.sources", "official");
        bareSource.setProperty("mcloader.injector.source.official", "original");
        bareSource.setProperty("mcloader.injector.source", "original");
        assertThrows(IllegalArgumentException.class, () -> RuleTable.parse(null, bareSource));

        // Missing source definition for declared id
        Properties missingDef = new Properties();
        missingDef.setProperty("mcloader.injector.sources", "bmclapi,official");
        missingDef.setProperty("mcloader.injector.source.bmclapi", "http://a.invalid/=>http://b.invalid/");
        assertThrows(IllegalArgumentException.class, () -> RuleTable.parse(null, missingDef));

        // Orphan source definition not in sources list
        Properties orphanDef = new Properties();
        orphanDef.setProperty("mcloader.injector.sources", "bmclapi");
        orphanDef.setProperty("mcloader.injector.source.bmclapi", "http://a.invalid/=>http://b.invalid/");
        orphanDef.setProperty("mcloader.injector.source.extra", "original");
        assertThrows(IllegalArgumentException.class, () -> RuleTable.parse(null, orphanDef));

        // Invalid, empty, or duplicate source IDs
        for (String badIds : new String[] {"", " ", "a,", ",a", "a,,b", "dup,dup", "bad/id", "bad:id", "bad id"}) {
            Properties bad = new Properties();
            bad.setProperty("mcloader.injector.sources", badIds);
            bad.setProperty("mcloader.injector.source.a", "original");
            bad.setProperty("mcloader.injector.source.b", "original");
            bad.setProperty("mcloader.injector.source.dup", "original");
            assertThrows(badIds, IllegalArgumentException.class, () -> RuleTable.parse(null, bad));
        }

        // Duplicate prefix within the same source is rejected
        Properties dupWithinSource = new Properties();
        dupWithinSource.setProperty("mcloader.injector.sources", "bmclapi");
        dupWithinSource.setProperty("mcloader.injector.source.bmclapi",
                "http://a.invalid/=>http://m1.invalid/|http://a.invalid/=>http://m2.invalid/");
        assertThrows(IllegalArgumentException.class, () -> RuleTable.parse(null, dupWithinSource));
    }

    @Test public void parsesAndValidatesTimeoutsAndTempDir() throws Exception {
        Properties custom = new Properties();
        custom.setProperty("mcloader.injector.sources", "official");
        custom.setProperty("mcloader.injector.source.official", "original");
        custom.setProperty("mcloader.injector.connectTimeout", "0");
        custom.setProperty("mcloader.injector.readTimeout", "4500");
        custom.setProperty("mcloader.injector.tempDir", "/tmp/mcloader-test-spill");
        RuleTable parsed = RuleTable.parse(null, custom);
        assertEquals(0, parsed.connectTimeoutMs);
        assertEquals(4500, parsed.readTimeoutMs);
        assertEquals(Paths.get("/tmp/mcloader-test-spill"), parsed.tempDir);
        assertFalse(parsed.eventsStderr);

        custom.setProperty("mcloader.injector.events", " stderr ");
        assertTrue(RuleTable.parse(null, custom).eventsStderr);
        custom.setProperty("mcloader.injector.events", " none ");
        assertFalse(RuleTable.parse(null, custom).eventsStderr);

        for (String badEvents : new String[] {"", " ", "true", "stdout", "json"}) {
            Properties invalidEvents = new Properties();
            invalidEvents.setProperty("mcloader.injector.rule", "http://a.invalid/=>http://b.invalid/");
            invalidEvents.setProperty("mcloader.injector.events", badEvents);
            assertThrows(badEvents, IllegalArgumentException.class, () -> RuleTable.parse(null, invalidEvents));
        }

        for (String badTimeout : new String[] {"", " ", "-1", "abc"}) {
            Properties badConnect = new Properties();
            badConnect.setProperty("mcloader.injector.rule", "http://a.invalid/=>http://b.invalid/");
            badConnect.setProperty("mcloader.injector.connectTimeout", badTimeout);
            assertThrows(badTimeout, IllegalArgumentException.class, () -> RuleTable.parse(null, badConnect));

            Properties badRead = new Properties();
            badRead.setProperty("mcloader.injector.rule", "http://a.invalid/=>http://b.invalid/");
            badRead.setProperty("mcloader.injector.readTimeout", badTimeout);
            assertThrows(badTimeout, IllegalArgumentException.class, () -> RuleTable.parse(null, badRead));
        }

        Properties blankTemp = new Properties();
        blankTemp.setProperty("mcloader.injector.rule", "http://a.invalid/=>http://b.invalid/");
        blankTemp.setProperty("mcloader.injector.tempDir", "   ");
        assertThrows(IllegalArgumentException.class, () -> RuleTable.parse(null, blankTemp));

        Path regularFile = Files.createTempFile("injector-not-a-dir-", ".tmp");
        try {
            Properties fileAsTempDir = new Properties();
            fileAsTempDir.setProperty("mcloader.injector.rule", "http://a.invalid/=>http://b.invalid/");
            fileAsTempDir.setProperty("mcloader.injector.tempDir", regularFile.toString());
            assertThrows(IllegalArgumentException.class, () -> RuleTable.parse(null, fileAsTempDir));
        } finally {
            Files.deleteIfExists(regularFile);
        }
    }
}
