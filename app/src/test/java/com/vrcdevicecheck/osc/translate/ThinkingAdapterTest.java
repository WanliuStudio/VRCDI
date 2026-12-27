package com.vrcdevicecheck.osc.translate;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ThinkingAdapterTest {

    private static int first(TranslateProvider p, String model) {
        List<Integer> c = ThinkingAdapter.candidates(p, model);
        assertFalse("candidates empty", c.isEmpty());
        return c.get(0);
    }

    @Test
    public void effortNormalizationAndMapping() {
        assertEquals("low", ThinkingAdapter.normalizeEffort("LOW"));
        assertEquals("medium", ThinkingAdapter.normalizeEffort(" medium "));
        assertEquals("high", ThinkingAdapter.normalizeEffort("unknown"));
        assertEquals("high", ThinkingAdapter.normalizeEffort(null));
        assertEquals("max", ThinkingAdapter.normalizeEffort("max"));
        // low/high/max 三档平台：medium 并入 high
        assertEquals("high", ThinkingAdapter.mapLhm("medium"));
        assertEquals("low", ThinkingAdapter.mapLhm("low"));
        assertEquals("max", ThinkingAdapter.mapLhm("max"));
        // low/medium/high 三档平台：max 并入 high
        assertEquals("medium", ThinkingAdapter.mapOai("medium"));
        assertEquals("high", ThinkingAdapter.mapOai("max"));
    }

    @Test
    public void deepSeekOfficialSendsThinkingToggleAndEffort() {
        TranslateProvider ds = TranslateProvider.findMt("deepseek_mt");
        assertEquals(ThinkingAdapter.STYLE_DEEPSEEK, first(ds, "deepseek-flash"));

        ThinkingAdapter.Patch off = ThinkingAdapter.patch(ThinkingAdapter.STYLE_DEEPSEEK, false, "max");
        assertEquals("disabled", off.thinkingType);
        assertNull(off.reasoningEffort);
        assertNull(off.enableThinking);

        ThinkingAdapter.Patch on = ThinkingAdapter.patch(ThinkingAdapter.STYLE_DEEPSEEK, true, "max");
        assertEquals("enabled", on.thinkingType);
        assertEquals("max", on.reasoningEffort);
        assertEquals("high", ThinkingAdapter.patch(ThinkingAdapter.STYLE_DEEPSEEK, true, "medium").reasoningEffort);

        // 第三方托管的 DeepSeek：主选同样是 DeepSeek 协议，后面带兜底候选
        List<Integer> hosted = ThinkingAdapter.candidates(TranslateProvider.findMt("scnet_mt"),
                "DeepSeek-V4.1-Flash-1017");
        assertEquals(ThinkingAdapter.STYLE_DEEPSEEK, hosted.get(0).intValue());
        assertTrue(hosted.contains(ThinkingAdapter.STYLE_NONE));

        // 老 R1 / reasoner 不发参数
        assertEquals(ThinkingAdapter.STYLE_NONE, first(ds, "deepseek-reasoner"));
        assertEquals(ThinkingAdapter.STYLE_NONE, first(TranslateProvider.findMt("scnet_mt"), "DeepSeek-R1-Distill-Qwen-7B"));
    }

    @Test
    public void qwenAndLingUseEnableThinking() {
        ThinkingAdapter.Patch on = ThinkingAdapter.patch(ThinkingAdapter.STYLE_ENABLE_THINKING, true, "max");
        assertEquals(Boolean.TRUE, on.enableThinking);
        assertNull(on.thinkingType);
        assertNull(on.reasoningEffort);
        ThinkingAdapter.Patch off = ThinkingAdapter.patch(ThinkingAdapter.STYLE_ENABLE_THINKING, false, "max");
        assertEquals(Boolean.FALSE, off.enableThinking);

        assertEquals(ThinkingAdapter.STYLE_ENABLE_THINKING,
                first(TranslateProvider.findMt("dashscope_mt"), "qwen-flash"));
        assertEquals(ThinkingAdapter.STYLE_ENABLE_THINKING,
                first(TranslateProvider.findMt("siliconflow_mt"), "Qwen/Qwen3.8-27B"));
        assertEquals(ThinkingAdapter.STYLE_ENABLE_THINKING,
                first(TranslateProvider.findMt("antdigital_mt"), "lingdt-3.0-flash"));
        assertEquals(ThinkingAdapter.STYLE_NONE,
                first(TranslateProvider.findMt("siliconflow_mt"), "Qwen/Qwen2.5-7B-Instruct"));
        assertEquals(ThinkingAdapter.STYLE_NONE,
                first(TranslateProvider.findMt("antdigital_mt"), "lingdt-2.6-flash"));
    }

    @Test
    public void glmFamilies() {
        TranslateProvider zhipu = TranslateProvider.findMt("zhipu_mt");
        // GLM-5.3 / 5.4 始终思考，只支持 reasoning_effort(low/high/max)，关闭时用 low
        assertEquals(ThinkingAdapter.STYLE_EFFORT_LHM, first(zhipu, "glm-5.3"));
        ThinkingAdapter.Patch off = ThinkingAdapter.patch(ThinkingAdapter.STYLE_EFFORT_LHM, false, "max");
        assertEquals("low", off.reasoningEffort);
        assertNull(off.thinkingType);
        ThinkingAdapter.Patch on = ThinkingAdapter.patch(ThinkingAdapter.STYLE_EFFORT_LHM, true, "max");
        assertEquals("max", on.reasoningEffort);

        assertEquals(ThinkingAdapter.STYLE_EFFORT_LHM, first(zhipu, "glm-5.4"));
        // GLM-5.2：thinking.type + reasoning_effort
        assertEquals(ThinkingAdapter.STYLE_TOGGLE_EFFORT_LHM, first(zhipu, "glm-5.2"));
        ThinkingAdapter.Patch g52off = ThinkingAdapter.patch(ThinkingAdapter.STYLE_TOGGLE_EFFORT_LHM, false, "max");
        assertEquals("disabled", g52off.thinkingType);
        assertNull(g52off.reasoningEffort);
        ThinkingAdapter.Patch g52on = ThinkingAdapter.patch(ThinkingAdapter.STYLE_TOGGLE_EFFORT_LHM, true, "high");
        assertEquals("enabled", g52on.thinkingType);
        assertEquals("high", g52on.reasoningEffort);
        // GLM-5 / 5.1 / 4.6 / 4.5：只有 thinking.type
        assertEquals(ThinkingAdapter.STYLE_TOGGLE, first(zhipu, "glm-5"));
        assertEquals(ThinkingAdapter.STYLE_TOGGLE, first(zhipu, "glm-4.6"));
        // GLM-4-flash 等老模型不发
        assertEquals(ThinkingAdapter.STYLE_NONE, first(zhipu, "glm-4-flash"));
    }

    @Test
    public void kimiFamilies() {
        TranslateProvider moonshot = TranslateProvider.findMt("moonshot_mt");
        assertEquals(ThinkingAdapter.STYLE_EFFORT_LHM, first(moonshot, "kimi-k3"));
        assertEquals(ThinkingAdapter.STYLE_EFFORT_LHM, first(moonshot, "kimi-k3.1-pro"));
        assertEquals(ThinkingAdapter.STYLE_NONE, first(moonshot, "kimi-k2.7-code"));
        assertEquals(ThinkingAdapter.STYLE_TOGGLE, first(moonshot, "kimi-k2.6"));
        assertEquals(ThinkingAdapter.STYLE_TOGGLE, first(moonshot, "kimi-k2.5"));
        assertEquals(ThinkingAdapter.STYLE_NONE, first(moonshot, "moonshot-v1-8k"));
    }

    @Test
    public void doubaoAndOpenAiStyleEffort() {
        TranslateProvider volc = TranslateProvider.findMt("volcengine_mt");
        assertEquals(ThinkingAdapter.STYLE_TOGGLE_EFFORT_OAI, first(volc, "doubao-seed-2-2-turbo-261215"));
        ThinkingAdapter.Patch on = ThinkingAdapter.patch(ThinkingAdapter.STYLE_TOGGLE_EFFORT_OAI, true, "max");
        assertEquals("enabled", on.thinkingType);
        assertEquals("high", on.reasoningEffort); // max -> high
        ThinkingAdapter.Patch off = ThinkingAdapter.patch(ThinkingAdapter.STYLE_TOGGLE_EFFORT_OAI, false, "max");
        assertEquals("disabled", off.thinkingType);
        assertNull(off.reasoningEffort);

        // gpt-oss / GPT-5+ / Gemini / Grok 只有 reasoning_effort(low/medium/high)
        assertEquals(ThinkingAdapter.STYLE_EFFORT_OAI, first(TranslateProvider.findMt("groq_mt"), "openai/gpt-oss-20b"));
        assertEquals(ThinkingAdapter.STYLE_EFFORT_OAI, first(TranslateProvider.findMt("openai_mt"), "gpt-5"));
        assertEquals(ThinkingAdapter.STYLE_EFFORT_OAI, first(TranslateProvider.findMt("gemini_mt"), "gemini-2.5-flash"));
        ThinkingAdapter.Patch ooff = ThinkingAdapter.patch(ThinkingAdapter.STYLE_EFFORT_OAI, false, "max");
        assertEquals("low", ooff.reasoningEffort);
        ThinkingAdapter.Patch oon = ThinkingAdapter.patch(ThinkingAdapter.STYLE_EFFORT_OAI, true, "medium");
        assertEquals("medium", oon.reasoningEffort);
        // 非推理模型不发
        assertEquals(ThinkingAdapter.STYLE_NONE, first(TranslateProvider.findMt("openai_mt"), "gpt-4o-mini"));
    }

    @Test
    public void openCodeAndCustomFallbackCandidates() {
        List<Integer> oc = ThinkingAdapter.candidates(TranslateProvider.findMt("opencode_mt"), "deepseek-v4.1-flash");
        assertEquals(ThinkingAdapter.STYLE_EFFORT_LHM, oc.get(0).intValue());
        assertTrue(oc.contains(ThinkingAdapter.STYLE_NONE));

        // 自定义 / 中转站：未知模型给候选链，400 后逐个试
        List<Integer> custom = ThinkingAdapter.candidates(TranslateProvider.findMt("custom_mt"), "whatever-model-v9");
        assertTrue(custom.size() >= 3);
        assertEquals(ThinkingAdapter.STYLE_NONE, custom.get(custom.size() - 1).intValue());
        assertTrue(ThinkingAdapter.anyRealStyle(custom));

        // 未知模型在固定厂商的 OpenAI 服务商上不发任何字段
        List<Integer> unknownOpenAi = ThinkingAdapter.candidates(TranslateProvider.findMt("openai_mt"), "my-finetune");
        assertEquals(1, unknownOpenAi.size());
        assertEquals(ThinkingAdapter.STYLE_NONE, unknownOpenAi.get(0).intValue());
        assertFalse(ThinkingAdapter.anyRealStyle(unknownOpenAi));
    }

    @Test
    public void minimaxAlwaysThinksWithFourLevelEffort() {
        TranslateProvider ant = TranslateProvider.findMt("antdigital_mt");
        assertEquals(ThinkingAdapter.STYLE_EFFORT_ALL, first(ant, "minimax-m4"));
        // 官方 MiniMax 平台：模型名大小写不同、带 Highspeed 后缀，同样走四档 effort
        TranslateProvider mm = TranslateProvider.findMt("minimax_mt");
        assertEquals(ThinkingAdapter.STYLE_EFFORT_ALL, first(mm, "MiniMax-M4-Highspeed"));
        assertTrue(ThinkingAdapter.candidates(mm, "MiniMax-M4").contains(ThinkingAdapter.STYLE_EFFORT_OAI));
        // 平台上的 DeepSeek-Flash 仍按 DeepSeek 协议（thinking.type=disabled 实测有效）
        assertEquals(ThinkingAdapter.STYLE_DEEPSEEK, first(mm, "DeepSeek-Flash"));
        ThinkingAdapter.Patch on = ThinkingAdapter.patch(ThinkingAdapter.STYLE_EFFORT_ALL, true, "medium");
        assertEquals("medium", on.reasoningEffort);
        assertNull(on.thinkingType);
        assertEquals("max", ThinkingAdapter.patch(ThinkingAdapter.STYLE_EFFORT_ALL, true, "max").reasoningEffort);
        ThinkingAdapter.Patch off = ThinkingAdapter.patch(ThinkingAdapter.STYLE_EFFORT_ALL, false, "max");
        assertEquals("low", off.reasoningEffort);
        assertTrue(off.thinkingType == null && off.enableThinking == null);
    }

    @Test
    public void omitTemperatureForFixedSamplingModels() {
        assertTrue(ThinkingAdapter.omitTemperature("kimi-k3.1-pro"));
        assertTrue(ThinkingAdapter.omitTemperature("moonshot-v1-8k"));
        assertTrue(ThinkingAdapter.omitTemperature("gpt-5.4-mini"));
        assertTrue(ThinkingAdapter.omitTemperature("o4-mini"));
        assertFalse(ThinkingAdapter.omitTemperature("deepseek-flash"));
        assertFalse(ThinkingAdapter.omitTemperature("glm-5.4"));
        assertFalse(ThinkingAdapter.omitTemperature("openai/gpt-oss-20b"));
        assertFalse(ThinkingAdapter.omitTemperature("qwen3.6-plus"));
        assertFalse(ThinkingAdapter.omitTemperature("minimax-m4"));
        assertFalse(ThinkingAdapter.omitTemperature(null));
    }

    @Test
    public void patchIsNeverEmptyForRealStylesWhenEnabled() {
        int[] styles = {ThinkingAdapter.STYLE_DEEPSEEK, ThinkingAdapter.STYLE_TOGGLE,
                ThinkingAdapter.STYLE_TOGGLE_EFFORT_LHM, ThinkingAdapter.STYLE_TOGGLE_EFFORT_OAI,
                ThinkingAdapter.STYLE_ENABLE_THINKING, ThinkingAdapter.STYLE_EFFORT_LHM,
                ThinkingAdapter.STYLE_EFFORT_OAI, ThinkingAdapter.STYLE_EFFORT_ALL};
        for (int style : styles) {
            ThinkingAdapter.Patch on = ThinkingAdapter.patch(style, true, "high");
            assertFalse("style " + style + " enabled patch empty", on.isEmpty());
            ThinkingAdapter.Patch off = ThinkingAdapter.patch(style, false, "high");
            assertNotNull(off);
            assertFalse("style " + style + " disabled patch empty", off.isEmpty());
        }
        assertTrue(ThinkingAdapter.patch(ThinkingAdapter.STYLE_NONE, true, "max").isEmpty());
    }
}
