package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link PromptError}: classification of provider prompt errors
 * (signal precedence unauth &gt; limit &gt; rate), wrapper/JSON
 * stripping in {@link PromptError#clean}, the spec display copy,
 * and the exact-token stop-reason predicate. Robolectric runner
 * follows the existing home-test pattern.
 */
@RunWith(RobolectricTestRunner.class)
public class PromptErrorTest {

    @Test public void unauthenticatedFromCapturedFixtureShape() {
        String raw = "Internal error: Provider request failed with HTTP 400: [{\n"
            + "  \"error\": {\n    \"code\": 400,\n"
            + "    \"message\": \"Missing or invalid Authorization header.\",\n"
            + "    \"status\": \"INVALID_ARGUMENT\"\n  }\n}]";
        assertEquals(PromptError.Kind.UNAUTHENTICATED, PromptError.classify(raw));
        assertEquals("Missing or invalid Authorization header.", PromptError.clean(raw));
    }

    @Test public void rateLimited429AndResourceExhausted() {
        assertEquals(PromptError.Kind.RATE_LIMITED,
            PromptError.classify("Provider request failed with HTTP 429: too many requests"));
        assertEquals(PromptError.Kind.RATE_LIMITED,
            PromptError.classify("{\"error\":{\"status\":\"RESOURCE_EXHAUSTED\"}}"));
    }

    @Test public void limitQuotaAndBilling() {
        assertEquals(PromptError.Kind.LIMIT,
            PromptError.classify("insufficient_quota: you exceeded your current quota"));
        assertEquals(PromptError.Kind.LIMIT, PromptError.classify("Usage limit reached"));
    }

    @Test public void unauthenticatedBeatsLimitOnPrecedence() {
        assertEquals(PromptError.Kind.UNAUTHENTICATED,
            PromptError.classify("401 unauthorized: billing quota also exceeded"));
    }

    @Test public void unknownAndNullAreGeneric() {
        assertEquals(PromptError.Kind.GENERIC, PromptError.classify(null));
        assertEquals(PromptError.Kind.GENERIC, PromptError.classify(""));
        assertEquals(PromptError.Kind.GENERIC, PromptError.classify("acp not running"));
        assertEquals(PromptError.Kind.GENERIC, PromptError.classify("socket exploded"));
    }

    @Test public void cleanStripsWrappersAndCapsLength() {
        assertEquals("boom", PromptError.clean("prompt error: Internal error: boom"));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 400; i++) sb.append('x');
        String longRaw = sb.toString();
        String cleaned = PromptError.clean(longRaw);
        assertTrue(cleaned.length() <= 241 && cleaned.endsWith("\u2026"));
        assertEquals("The provider returned an error.", PromptError.clean("prompt error:  "));
        assertEquals("The provider returned an error.", PromptError.clean(null));
    }

    @Test public void labelsAndGuidanceAreTheSpecCopy() {
        assertEquals("Not signed in", PromptError.label(PromptError.Kind.UNAUTHENTICATED));
        assertEquals("Limit reached", PromptError.label(PromptError.Kind.LIMIT));
        assertEquals("Rate limited", PromptError.label(PromptError.Kind.RATE_LIMITED));
        assertEquals("Something went wrong", PromptError.label(PromptError.Kind.GENERIC));
        assertEquals("The provider rejected your sign-in. Run `opencode auth login` in the terminal, then retry.",
            PromptError.guidance(PromptError.Kind.UNAUTHENTICATED));
        assertEquals("This account hit its limit for this model. Switching models usually helps.",
            PromptError.guidance(PromptError.Kind.LIMIT));
        assertEquals("The provider is busy \u2014 your message didn't go through. Wait a moment, then retry.",
            PromptError.guidance(PromptError.Kind.RATE_LIMITED));
        assertEquals("", PromptError.guidance(PromptError.Kind.GENERIC));
        assertEquals("", PromptError.guidance(null));
        assertEquals("Something went wrong", PromptError.label(null));
    }

    @Test public void normalStopReasonsAreExactTokensOnly() {
        assertTrue(PromptError.isNormalStopReason("end_turn"));
        assertTrue(PromptError.isNormalStopReason(" max_tokens "));
        assertTrue(PromptError.isNormalStopReason("MAX_TURN_REQUESTS"));
        assertFalse(PromptError.isNormalStopReason("end_turn reached unexpectedly"));
        assertFalse(PromptError.isNormalStopReason("prompt error: end_turn"));
        assertFalse(PromptError.isNormalStopReason("cancelled"));
        assertFalse(PromptError.isNormalStopReason(null));
        assertFalse(PromptError.isNormalStopReason(""));
    }

    @Test public void promptErrorStatusPredicateMatchesPrefixOnly() {
        assertTrue(PromptError.isPromptErrorStatus("prompt error: boom"));
        assertFalse(PromptError.isPromptErrorStatus("session/list failed: acp not running"));
        assertFalse(PromptError.isPromptErrorStatus("acp not running"));
        assertFalse(PromptError.isPromptErrorStatus(null));
    }
}
