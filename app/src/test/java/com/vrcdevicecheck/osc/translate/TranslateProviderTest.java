package com.vrcdevicecheck.osc.translate;

import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class TranslateProviderTest {

    @Test
    public void idsAreUniqueWithinEachRole() {
        Set<String> asrIds = new HashSet<>();
        for (TranslateProvider p : TranslateProvider.ASR) {
            assertTrue("duplicate asr id: " + p.id, asrIds.add(p.id));
            assertFalse(p.label.isEmpty());
            assertFalse(p.keyId.isEmpty());
        }
        Set<String> mtIds = new HashSet<>();
        for (TranslateProvider p : TranslateProvider.MT) {
            assertTrue("duplicate mt id: " + p.id, mtIds.add(p.id));
            assertFalse(p.label.isEmpty());
            assertFalse(p.keyId.isEmpty());
        }
    }

    @Test
    public void deepSeekSharesOneKeyAcrossAsrAndMt() {
        TranslateProvider asr = TranslateProvider.findAsr("deepseek_asr");
        TranslateProvider mt = TranslateProvider.findMt("deepseek_mt");
        assertEquals("deepseek", asr.keyId);
        assertEquals("deepseek", mt.keyId);
        assertSame(TranslateProvider.DEFAULT_ASR, asr);
        assertSame(TranslateProvider.DEFAULT_MT, mt);
    }

    @Test
    public void unknownIdFallsBackToDefault() {
        assertSame(TranslateProvider.DEFAULT_ASR, TranslateProvider.findAsr("nope"));
        assertSame(TranslateProvider.DEFAULT_MT, TranslateProvider.findMt(null));
    }

    @Test
    public void allChatProvidersSupportThinkingSwitchAndOthersDoNot() {
        // 所有 OpenAI Chat Completions 协议的服务商都显示思考模式开关，具体参数由 ThinkingAdapter 按平台+模型适配
        assertTrue(TranslateProvider.findMt("deepseek_mt").supportsThinking());
        assertTrue(TranslateProvider.findMt("custom_mt").supportsThinking());
        assertTrue(TranslateProvider.findMt("openai_mt").supportsThinking());
        assertTrue(TranslateProvider.findMt("siliconflow_mt").supportsThinking());
        assertTrue(TranslateProvider.findMt("dashscope_mt").supportsThinking());
        assertTrue(TranslateProvider.findMt("zhipu_mt").supportsThinking());
        assertTrue(TranslateProvider.findMt("moonshot_mt").supportsThinking());
        assertTrue(TranslateProvider.findMt("volcengine_mt").supportsThinking());
        assertTrue(TranslateProvider.findMt("groq_mt").supportsThinking());
        assertTrue(TranslateProvider.findMt("gemini_mt").supportsThinking());
        assertTrue(TranslateProvider.findMt("antdigital_mt").supportsThinking());
        assertTrue(TranslateProvider.findMt("scnet_mt").supportsThinking());
        assertTrue(TranslateProvider.findMt("opencode_mt").supportsThinking());
        assertTrue(TranslateProvider.findMt("minimax_mt").supportsThinking());
        // 非对话接口不显示：机器翻译接口与所有 ASR
        assertFalse(TranslateProvider.findMt("msedge_mt").supportsThinking());
        assertFalse(TranslateProvider.findMt("mymemory_mt").supportsThinking());
        assertFalse(TranslateProvider.findMt("deepl_mt").supportsThinking());
        assertFalse(TranslateProvider.findMt("azure_mt").supportsThinking());
        assertFalse(TranslateProvider.findMt("baidu_mt").supportsThinking());
        for (TranslateProvider p : TranslateProvider.ASR) {
            assertFalse(p.id, p.supportsThinking());
        }
    }

    @Test
    public void newPlatformProvidersAreRegisteredWithHttpsEndpoints() {
        TranslateProvider ant = TranslateProvider.findMt("antdigital_mt");
        assertEquals("https://maas-api.antdigital.com/v1", ant.baseUrl);
        assertEquals(TranslateProvider.PROTO_OPENAI_CHAT, ant.protocol);
        assertTrue(ant.usesModel);
        // 2026-12-27 用真实 Key 验证过的可用默认模型（DeepSeek V4.1 Flash）
        assertEquals("deepseek-v4.1-flash-1214", ant.model);

        TranslateProvider scnet = TranslateProvider.findMt("scnet_mt");
        assertEquals("https://api.scnet.cn/api/llm/v1", scnet.baseUrl);
        assertEquals(TranslateProvider.PROTO_OPENAI_CHAT, scnet.protocol);

        TranslateProvider opencode = TranslateProvider.findMt("opencode_mt");
        assertEquals("https://opencode.ai/inference/go/openai/v1", opencode.baseUrl);
        assertEquals(TranslateProvider.PROTO_OPENAI_CHAT, opencode.protocol);

        TranslateProvider minimax = TranslateProvider.findMt("minimax_mt");
        assertEquals("https://api.minimaxi.com/v1", minimax.baseUrl);
        assertEquals(TranslateProvider.PROTO_OPENAI_CHAT, minimax.protocol);
        assertEquals("MiniMax-M4-Highspeed", minimax.model);
        assertTrue(minimax.usesModel);
    }

    @Test
    public void protocolsMatchRole() {
        for (TranslateProvider p : TranslateProvider.ASR) {
            assertTrue(p.id,
                    p.protocol == TranslateProvider.PROTO_DEEPSEEK_ASR
                            || p.protocol == TranslateProvider.PROTO_OPENAI_ASR
                            || p.protocol == TranslateProvider.PROTO_AZURE_SPEECH);
            assertFalse(p.id, p.thinkingOff);
        }
        for (TranslateProvider p : TranslateProvider.MT) {
            assertTrue(p.id,
                    p.protocol == TranslateProvider.PROTO_OPENAI_CHAT
                            || p.protocol == TranslateProvider.PROTO_DEEPL
                            || p.protocol == TranslateProvider.PROTO_MS_EDGE_FREE
                            || p.protocol == TranslateProvider.PROTO_MYMEMORY
                            || p.protocol == TranslateProvider.PROTO_AZURE_TRANSLATOR
                            || p.protocol == TranslateProvider.PROTO_BAIDU);
        }
    }

    @Test
    public void freeKeylessProvidersAreAvailableAndHiddenKey() {
        TranslateProvider edge = TranslateProvider.findMt("msedge_mt");
        TranslateProvider memory = TranslateProvider.findMt("mymemory_mt");
        assertEquals(TranslateProvider.PROTO_MS_EDGE_FREE, edge.protocol);
        assertEquals(TranslateProvider.PROTO_MYMEMORY, memory.protocol);
        assertTrue(edge.keyOptional);
        assertTrue(edge.keyHidden);
        assertTrue(memory.keyOptional);
        assertFalse(memory.keyHidden);
        assertEquals("https://edge.microsoft.com", edge.baseUrl);
        assertEquals("https://api.mymemory.translated.net", memory.baseUrl);
    }

    @Test
    public void azureAndBaiduUseCompositeKeysAndCustomHints() {
        TranslateProvider azure = TranslateProvider.findMt("azure_mt");
        TranslateProvider baidu = TranslateProvider.findMt("baidu_mt");
        TranslateProvider speech = TranslateProvider.findAsr("azure_speech_asr");
        assertTrue(TranslateSettings.needsCompositeKey(azure.protocol));
        assertTrue(TranslateSettings.needsCompositeKey(baidu.protocol));
        assertTrue(TranslateSettings.needsCompositeKey(speech.protocol));
        assertFalse(TranslateSettings.needsCompositeKey(TranslateProvider.PROTO_OPENAI_CHAT));
        assertFalse(TranslateSettings.needsCompositeKey(TranslateProvider.PROTO_MYMEMORY));
        assertTrue(azure.keyHintRes != 0);
        assertTrue(baidu.keyHintRes != 0);
        assertTrue(speech.keyHintRes != 0);
        assertTrue(speech.modelHintRes != 0);
        assertEquals("zh-CN", speech.model);
        assertTrue(speech.usesModel);
    }

    @Test
    public void fallbackProvidersExist() {
        assertNotNull(TranslateProvider.findAsr(TranslateProvider.FALLBACK_ASR_ID));
        assertNotNull(TranslateProvider.findMt(TranslateProvider.FALLBACK_MT_ID));
        assertEquals(TranslateProvider.FALLBACK_ASR_ID, TranslateProvider.findAsr(TranslateProvider.FALLBACK_ASR_ID).id);
        assertEquals(TranslateProvider.FALLBACK_MT_ID, TranslateProvider.findMt(TranslateProvider.FALLBACK_MT_ID).id);
    }

    @Test
    public void customProvidersRequireUserBaseUrlAndHaveNoDefaultModel() {
        TranslateProvider asr = TranslateProvider.findAsr("custom_asr");
        TranslateProvider mt = TranslateProvider.findMt("custom_mt");
        assertTrue(asr.custom);
        assertTrue(mt.custom);
        assertEquals("", asr.baseUrl);
        assertEquals("", mt.baseUrl);
        assertEquals("", mt.model);
        assertTrue(asr.usesModel);
        assertTrue(mt.usesModel);
    }

    @Test
    public void builtInProvidersHaveHttpsBaseUrlAndValidModels() {
        for (TranslateProvider p : TranslateProvider.ASR) {
            if (p.custom) continue;
            assertTrue(p.id, p.baseUrl.startsWith("https://"));
            assertFalse(p.id, p.baseUrl.endsWith("/"));
            if (p.usesModel) assertFalse("model default missing: " + p.id, p.model.isEmpty());
        }
        for (TranslateProvider p : TranslateProvider.MT) {
            if (p.custom) continue;
            assertTrue(p.id, p.baseUrl.startsWith("https://"));
            assertFalse(p.id, p.baseUrl.endsWith("/"));
            if (p.usesModel) assertFalse("model default missing: " + p.id, p.model.isEmpty());
            if (p.keyHidden) assertTrue(p.id, p.keyOptional);
        }
    }

    @Test
    public void normalizeBaseUrlStripsTrailingSlashes() {
        assertEquals("https://api.example.com/v1",
                TranslateProvider.normalizeBaseUrl("  https://api.example.com/v1/// "));
        assertEquals("", TranslateProvider.normalizeBaseUrl(null));
    }

    @Test
    public void silenceWavIsValidMono16kPcmHeader() {
        byte[] wav = DeepSeekClient.silenceWav();
        assertNotNull(wav);
        assertEquals(44 + 16000 * 3 / 10 * 2, wav.length);
        assertEquals('R', wav[0]);
        assertEquals('I', wav[1]);
        assertEquals('F', wav[2]);
        assertEquals('F', wav[3]);
        assertEquals('W', wav[8]);
        assertEquals('A', wav[9]);
        assertEquals('V', wav[10]);
        assertEquals('E', wav[11]);
        int sampleRate = (wav[24] & 0xFF) | ((wav[25] & 0xFF) << 8)
                | ((wav[26] & 0xFF) << 16) | ((wav[27] & 0xFF) << 24);
        assertEquals(16000, sampleRate);
        int channels = (wav[22] & 0xFF) | ((wav[23] & 0xFF) << 8);
        assertEquals(1, channels);
        int bits = (wav[34] & 0xFF) | ((wav[35] & 0xFF) << 8);
        assertEquals(16, bits);
        int dataLen = (wav[40] & 0xFF) | ((wav[41] & 0xFF) << 8)
                | ((wav[42] & 0xFF) << 16) | ((wav[43] & 0xFF) << 24);
        assertEquals(wav.length - 44, dataLen);
    }
}
