package com.vrcdevicecheck.osc.translate;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DeepSeekClientTest {

    @Test
    public void stripsQuotesCodeFenceAndPrefix() {
        assertEquals("Hello", DeepSeekClient.cleanTranslation("\"Hello\""));
        assertEquals("Hello", DeepSeekClient.cleanTranslation("“Hello”"));
        assertEquals("Hello world", DeepSeekClient.cleanTranslation("```text\nHello\nworld\n```"));
        assertEquals("Hello there", DeepSeekClient.cleanTranslation("Translation: Hello there"));
        assertEquals("Hello", DeepSeekClient.cleanTranslation("  English：  Hello \n"));
    }

    @Test
    public void systemPromptContainsTargetAndOnlyOutputRule() {
        String p = DeepSeekClient.buildSystemPrompt("zh", "en", true);
        assertTrue(p.contains("Translate the player's message into English"));
        assertTrue(p.contains("Output only the translated text"));
        assertTrue(p.contains("VRChat"));
        assertTrue(p.contains("speech-to-text"));
        assertFalse(p.contains("{target}"));
        assertFalse(p.contains("{source}"));
    }

    @Test
    public void systemPromptForReverseMentionsTranscriptAndAutoSourceOmitsLikelyLine() {
        String p = DeepSeekClient.buildSystemPrompt("auto", "zh", false);
        assertTrue(p.contains("into Simplified Chinese"));
        assertTrue(p.contains("speech-to-text"));
        assertTrue(p.contains("VRChat"));
        assertFalse(p.contains("language is likely"));
        assertFalse(p.contains("{target}"));
    }

    @Test
    public void customPromptSupportsPlaceholdersAndBlankFallsBackToDefault() {
        assertEquals("Translate from Simplified Chinese to English.",
                DeepSeekClient.buildSystemPrompt("zh", "en", true, "  Translate from {source} to {target}.  "));
        assertEquals("Translate from the speaker's language to Japanese.",
                DeepSeekClient.buildSystemPrompt("auto", "ja", true, "Translate from {source} to {target}."));
        assertEquals("自定义提示词", DeepSeekClient.buildSystemPrompt("zh", "en", true, "自定义提示词"));
        assertEquals(DeepSeekClient.DEFAULT_FORWARD_PROMPT.replace("{target}", "English"),
                DeepSeekClient.buildSystemPrompt("zh", "en", true, "   "));
        assertEquals(DeepSeekClient.DEFAULT_REVERSE_PROMPT.replace("{target}", "Simplified Chinese"),
                DeepSeekClient.buildSystemPrompt("auto", "zh", false, null));
    }

    @Test
    public void thinkingEffortNormalization() {
        assertEquals("low", DeepSeekClient.normalizeThinkingEffort("LOW"));
        assertEquals("medium", DeepSeekClient.normalizeThinkingEffort("Medium"));
        assertEquals("high", DeepSeekClient.normalizeThinkingEffort("bogus"));
        assertEquals("high", DeepSeekClient.normalizeThinkingEffort(null));
        assertEquals("max", DeepSeekClient.normalizeThinkingEffort(" max "));
    }

    @Test
    public void unsupportedParamDetection() {
        assertTrue(DeepSeekClient.looksLikeUnsupportedParam("{\"error\":{\"message\":\"Unrecognized request argument: thinking\"}}"));
        assertTrue(DeepSeekClient.looksLikeUnsupportedParam("{\"error\":{\"message\":\"invalid_request_error: unsupported parameter reasoning_effort\"}}"));
        assertTrue(DeepSeekClient.looksLikeUnsupportedParam("未知参数 thinking"));
        assertFalse(DeepSeekClient.looksLikeUnsupportedParam("{\"error\":{\"message\":\"Model Not Exist\"}}"));
        assertFalse(DeepSeekClient.looksLikeUnsupportedParam(""));
        assertFalse(DeepSeekClient.looksLikeUnsupportedParam(null));
    }

    @Test
    public void errorKindsHaveNames() {
        assertEquals("NO_KEY", DeepSeekClient.kindName(DeepSeekClient.ERR_NO_KEY));
        assertEquals("AUTH", DeepSeekClient.kindName(DeepSeekClient.ERR_AUTH));
        assertEquals("UNKNOWN", DeepSeekClient.kindName(DeepSeekClient.ERR_UNKNOWN));
    }
}
