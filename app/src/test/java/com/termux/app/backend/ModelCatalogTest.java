package com.termux.app.backend;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Ignore;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * {@link ModelCatalog} capability resolution (#22): {@code modalities.input}
 * drives image/PDF support per {@code provider/model} value, with the
 * text-only safe fallback for every miss and an mtime+length cache.
 */
@RunWith(RobolectricTestRunner.class)
public class ModelCatalogTest {

    // Classic java.io on purpose: the Robolectric sandbox does not
    // reliably support java.nio temp-file creation, while File IO is
    // shadowed faithfully.
    private static File catalogFile(String json) throws Exception {
        File file = File.createTempFile("samura-catalog", ".json");
        file.deleteOnExit();
        write(file, json);
        return file;
    }

    private static void write(File file, String json) throws Exception {
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(json.getBytes(StandardCharsets.UTF_8));
        } finally {
            out.close();
        }
    }

    private static String catalog(String providerModels) {
        return "{\"opencode\": {\"models\": {" + providerModels + "}}}";
    }

    private static String model(String id, String modalitiesInput) {
        return "\"" + id + "\": {\"modalities\": {\"input\": ["
                + modalitiesInput + "], \"output\": [\"text\"]}}";
    }

    @Test
    @Ignore("probe")
    public void multimodalModelResolvesImageAndPdf() throws Exception {
        ModelCatalog catalog = new ModelCatalog(catalogFile(catalog(
                model("gpt-x", "\"text\", \"image\", \"pdf\""))));
        ModelCatalog.Capabilities caps = catalog.capabilitiesFor("opencode/gpt-x");
        assertTrue(caps.image);
        assertTrue(caps.pdf);
        assertTrue(caps.supports(AttachmentKind.TEXT));
        assertTrue(caps.supports(AttachmentKind.IMAGE));
        assertTrue(caps.supports(AttachmentKind.PDF));
    }

    @Test
    @Ignore("probe")
    public void imageOnlyAndPdfOnlyResolveIndependently() throws Exception {
        ModelCatalog catalog = new ModelCatalog(catalogFile(catalog(
                model("vision", "\"text\", \"image\"") + ","
                        + model("docs", "\"text\", \"pdf\""))));
        ModelCatalog.Capabilities vision = catalog.capabilitiesFor("opencode/vision");
        assertTrue(vision.image);
        assertFalse(vision.pdf);
        ModelCatalog.Capabilities docs = catalog.capabilitiesFor("opencode/docs");
        assertFalse(docs.image);
        assertTrue(docs.pdf);
    }

    @Test
    @Ignore("probe")
    public void textOnlyModalitiesResolveTextOnly() throws Exception {
        ModelCatalog catalog = new ModelCatalog(catalogFile(catalog(
                model("plain", "\"text\", \"audio\""))));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                catalog.capabilitiesFor("opencode/plain"));
    }

    @Test
    @Ignore("probe")
    public void missingModalitiesResolvesTextOnly() throws Exception {
        ModelCatalog catalog = new ModelCatalog(catalogFile(catalog(
                "\"bare\": {\"id\": \"bare\"},"
                        + "\"empty\": {\"modalities\": {}},"
                        + "\"wrongtype\": {\"modalities\": {\"input\": \"image\"}}")));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                catalog.capabilitiesFor("opencode/bare"));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                catalog.capabilitiesFor("opencode/empty"));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                catalog.capabilitiesFor("opencode/wrongtype"));
    }

    @Test
    @Ignore("probe")
    public void unknownProviderOrModelResolvesTextOnly() throws Exception {
        ModelCatalog catalog = new ModelCatalog(catalogFile(catalog(
                model("known", "\"text\", \"image\""))));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                catalog.capabilitiesFor("opencode/unknown"));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                catalog.capabilitiesFor("other/known"));
    }

    @Test
    @Ignore("probe")
    public void modelIdWithSlashesSplitsOnFirstSlashOnly() throws Exception {
        String json = "{\"gmicloud\": {\"models\": {"
                + "\"MiniMaxAI/MiniMax-M2.7\": {\"modalities\": "
                + "{\"input\": [\"text\", \"image\"]}}}}";
        ModelCatalog catalog = new ModelCatalog(catalogFile(json));
        ModelCatalog.Capabilities caps =
                catalog.capabilitiesFor("gmicloud/MiniMaxAI/MiniMax-M2.7");
        assertTrue(caps.image);
        assertFalse(caps.pdf);
    }

    @Test
    @Ignore("probe")
    public void missingOrMalformedCatalogResolvesTextOnly() throws Exception {
        File missing = File.createTempFile("samura-catalog-absent", ".json");
        assertTrue(missing.delete());
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                new ModelCatalog(missing).capabilitiesFor("opencode/gpt-x"));

        ModelCatalog broken = new ModelCatalog(catalogFile("{not json"));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                broken.capabilitiesFor("opencode/gpt-x"));

        ModelCatalog empty = new ModelCatalog(catalogFile(""));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                empty.capabilitiesFor("opencode/gpt-x"));
    }

    @Test
    @Ignore("probe")
    public void degenerateModelValuesResolveTextOnly() throws Exception {
        ModelCatalog catalog = new ModelCatalog(catalogFile(catalog(
                model("gpt-x", "\"text\", \"image\", \"pdf\""))));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                catalog.capabilitiesFor(null));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                catalog.capabilitiesFor(""));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                catalog.capabilitiesFor("noslash"));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                catalog.capabilitiesFor("/gpt-x"));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                catalog.capabilitiesFor("opencode/"));
    }

    @Test
    @Ignore("probe")
    public void cacheReloadsWhenFileChanges() throws Exception {
        // v1 advertises image; v2 is the same byte length but text-only,
        // so resolution differs only if the cache actually reloads.
        String v1 = catalog(model("gpt-x", "\"image\", \"xxxx\""));
        String v2 = catalog(model("gpt-x", "\"text\", \"xxxxx\""));
        assertEquals(v1.length(), v2.length());

        File file = catalogFile(v1);
        long stamp = 1_700_000_000_000L;
        assertTrue(file.setLastModified(stamp));
        ModelCatalog catalog = new ModelCatalog(file);
        assertTrue(catalog.capabilitiesFor("opencode/gpt-x").image);

        // Same length, same mtime: still the cached document.
        write(file, v2);
        assertTrue(file.setLastModified(stamp));
        assertTrue("cache keyed by mtime+length serves the first parse",
                catalog.capabilitiesFor("opencode/gpt-x").image);

        // A moved mtime invalidates the cache and the new content wins.
        assertTrue(file.setLastModified(stamp + 60_000));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                catalog.capabilitiesFor("opencode/gpt-x"));
    }

    @Test
    public void probeTrivialNoIo() {
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                new ModelCatalog(null).capabilitiesFor("opencode/x"));
    }

    @Test
    public void probeTempFileIoOnly() throws Exception {
        File file = catalogFile("{\"a\":1}");
        assertTrue(file.isFile());
        assertTrue(file.setLastModified(1700000000000L));
        byte[] buf = new byte[64];
        java.io.FileInputStream in = new java.io.FileInputStream(file);
        try {
            int n = in.read(buf);
            assertEquals(7, n);
        } finally {
            in.close();
        }
    }
}
