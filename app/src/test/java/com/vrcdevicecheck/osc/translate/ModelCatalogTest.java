package com.vrcdevicecheck.osc.translate;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ModelCatalogTest {

    @Test
    public void everyBuiltInProviderListsItsDefaultModelInPresets() {
        for (TranslateProvider p : TranslateProvider.MT) {
            if (!p.usesModel || p.custom || p.modelHintRes != 0) continue;
            List<String> list = Arrays.asList(ModelCatalog.presets(p.id));
            assertTrue(p.id + " 的预设列表里必须包含默认模型 " + p.model, list.contains(p.model));
        }
        for (TranslateProvider p : TranslateProvider.ASR) {
            if (!p.usesModel || p.custom || p.modelHintRes != 0) continue;
            List<String> list = Arrays.asList(ModelCatalog.presets(p.id));
            assertTrue(p.id + " 的预设列表里必须包含默认模型 " + p.model, list.contains(p.model));
        }
    }

    @Test
    public void optionsUsePresetsByDefaultAndMergeCurrentModel() {
        List<String> list = ModelCatalog.options("minimax_mt", "MiniMax-M4-Highspeed", null, "MiniMax-M4");
        assertTrue(list.contains("MiniMax-M4-Highspeed"));
        assertTrue(list.contains("MiniMax-M4"));
        assertTrue(list.contains("DeepSeek-Flash"));
        assertFalse("已下线的 MiniMax-M2.5 不应出现在预设里", list.contains("MiniMax-M2.5"));

        // 当前模型不在预设里（比如老版本手输过别的）也要补进列表，避免显示丢
        List<String> custom = ModelCatalog.options("deepseek_mt", "deepseek-flash", null, "my-custom-model");
        assertTrue(custom.contains("my-custom-model"));
        assertTrue(custom.contains("deepseek-flash"));
    }

    @Test
    public void fetchedListTakesPriorityAndIsSorted() {
        List<String> fetched = new ArrayList<String>(Arrays.asList("zeta-1", "alpha-2", null, "  ", "Beta-3"));
        List<String> list = ModelCatalog.options("deepseek_mt", "deepseek-flash", fetched, "zeta-1");
        // 拉取到的实时列表优先 + 补上默认模型，且按大小写不敏感排序
        assertEquals(Arrays.asList("alpha-2", "Beta-3", "zeta-1", "deepseek-flash"), list);
        assertFalse(list.contains("deepseek-v4-pro"));
    }

    @Test
    public void encodeDecodeRoundTripAndSanitize() {
        List<String> models = new ArrayList<String>(Arrays.asList("a-1", "b-2", "a-1", "c\ninjected", " d-4 "));
        String encoded = ModelCatalog.encode(models);
        assertEquals("a-1\nb-2\nd-4", encoded);
        assertEquals(Arrays.asList("a-1", "b-2", "d-4"), ModelCatalog.decode(encoded));
        assertTrue(ModelCatalog.decode(null).isEmpty());
        assertTrue(ModelCatalog.decode("").isEmpty());
        assertEquals("", ModelCatalog.encode(null));

        List<String> many = new ArrayList<String>();
        for (int i = 0; i < 250; i++) many.add("m-" + i);
        assertEquals(200, ModelCatalog.decode(ModelCatalog.encode(many)).size());
    }

    @Test
    public void customProvidersHaveNoPresets() {
        assertEquals(0, ModelCatalog.presets("custom_mt").length);
        assertEquals(0, ModelCatalog.presets("custom_asr").length);
        assertEquals(0, ModelCatalog.presets(null).length);
    }
}
