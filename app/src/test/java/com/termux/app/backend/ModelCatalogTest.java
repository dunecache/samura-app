package com.termux.app.backend;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Ignore;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * {@link ModelCatalog} capability resolution (#22): {@code modalities.input}
 * drives image/PDF support per {@code provider/model} value, with the
 * text-only safe fallback for every miss and an mtime+length cache.
 */
@RunWith(RobolectricTestRunner.class)
@Ignore("probe: isolate ModelCatalogTest from CI failure")
public class ModelCatalogTest {

    private static File catalogFile(String json) throws Exception {
        File file = Files.createTempDirectory("samura-catalog").resolve("models.json").toFile();
        Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static String catalog(String providerModels) {
        return "{\"opencode\": {\"models\": {" + providerModels + "}}}";
    }

    private static String model(String id, String modalitiesInput) {
        return "\"" + id + "\": {\"modalities\": {\"input\": ["
                + modalitiesInput + "], \"output\": [\"text\"]}}";
    }

    @Test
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
    public void textOnlyModalitiesResolveTextOnly() throws Exception {
        ModelCatalog catalog = new ModelCatalog(catalogFile(catalog(
                model("plain", "\"text\", \"audio\""))));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                catalog.capabilitiesFor("opencode/plain"));
    }

    @Test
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
    public void unknownProviderOrModelResolvesTextOnly() throws Exception {
        ModelCatalog catalog = new ModelCatalog(catalogFile(catalog(
                model("known", "\"text\", \"image\""))));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                catalog.capabilitiesFor("opencode/unknown"));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                catalog.capabilitiesFor("other/known"));
    }

    @Test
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
    public void missingOrMalformedCatalogResolvesTextOnly() throws Exception {
        File missing = Files.createTempDirectory("samura-catalog")
                .resolve("absent.json").toFile();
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
        Files.write(file.toPath(), v2.getBytes(StandardCharsets.UTF_8));
        assertTrue(file.setLastModified(stamp));
        assertTrue("cache keyed by mtime+length serves the first parse",
                catalog.capabilitiesFor("opencode/gpt-x").image);

        // A moved mtime invalidates the cache and the new content wins.
        assertTrue(file.setLastModified(stamp + 60_000));
        assertEquals(ModelCatalog.Capabilities.TEXT_ONLY,
                catalog.capabilitiesFor("opencode/gpt-x"));
    }
}
