package com.vrcdevicecheck.osc.translate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * 各服务商常用模型清单（纯 Java，可单测）。
 *
 * 玩家不用手打模型名：设置页用下拉列表选，默认给内置常用清单；
 * 点「刷新列表」会用 DeepSeekClient.listModels() 拉服务商 /models 覆盖（按 Key 实际可用为准）；
 * 想用列表外的模型（中转站/新模型）再选「自定义模型…」手输。
 *
 * 默认模型为空的（自定义服务商）不给内置清单，直接走手输。
 */
public final class ModelCatalog {

    private ModelCatalog() {
    }

    /** 内置常用模型（2026-12 按各平台文档/实测整理；拉取成功后被实时列表替代） */
    public static String[] presets(String providerId) {
        if (providerId == null) return new String[0];
        switch (providerId) {
            case "deepseek_mt":
                return new String[]{"deepseek-flash", "deepseek-v4-pro"};
            case "dashscope_mt":
                return new String[]{"qwen-flash", "qwen-plus", "qwen-max", "qwen-turbo"};
            case "zhipu_mt":
                return new String[]{"glm-4-flash", "glm-4.6", "glm-5", "glm-5.2", "glm-5.3", "glm-5.4"};
            case "siliconflow_mt":
                return new String[]{"Qwen/Qwen2.5-7B-Instruct", "Qwen/Qwen3-14B", "Qwen/Qwen3.8-27B",
                        "zai-org/GLM-5.3", "deepseek-ai/DeepSeek-R1"};
            case "moonshot_mt":
                return new String[]{"moonshot-v1-8k", "kimi-k2.6", "kimi-k3", "kimi-k3.1-pro"};
            case "volcengine_mt":
                return new String[]{"doubao-seed-2-2-turbo-261215", "doubao-seed-2-1-pro-260915",
                        "doubao-seed-2-0-lite-260428"};
            case "groq_mt":
                return new String[]{"openai/gpt-oss-20b", "openai/gpt-oss-120b"};
            case "openai_mt":
                return new String[]{"gpt-4o-mini", "gpt-5", "gpt-5-mini"};
            case "gemini_mt":
                return new String[]{"gemini-2.5-flash", "gemini-2.5-pro", "gemini-3-flash", "gemini-3-pro"};
            case "antdigital_mt":
                // 2026-12-27 实测该平台 /models 返回的可用模型（默认放第一个）
                return new String[]{"deepseek-v4.1-flash-1214", "deepseek-v4.1-flash-1017", "glm-5.4",
                        "qwen4-max", "kimi-k3.1-pro", "minimax-m4", "ling-3.2-flash", "ling-3.2-air",
                        "ling-3.1-flash", "qwen3.6-plus"};
            case "scnet_mt":
                return new String[]{"DeepSeek-V4.1-Flash-1017", "DeepSeek-V4.1-Flash", "DeepSeek-V4-Pro-0813",
                        "GLM-5.4", "GLM-5.3", "GLM-5.3-Flash", "Qwen3.8-Max", "Qwen3.8-Flash",
                        "Kimi-K3", "Kimi-K3.1-Pro", "MiniMax-M3"};
            case "opencode_mt":
                return new String[]{"deepseek-v4.1-flash", "deepseek-v4-flash", "deepseek-v4-pro",
                        "glm-5.3-flash", "glm-5.3", "glm-5.2", "kimi-k3", "kimi-k3.1-pro",
                        "kimi-k2.7-code", "kimi-k2.6", "qwen3.8-max", "qwen3.8-flash", "qwen3.7-plus",
                        "minimax-m3", "minimax-m2.7", "longcat-2.0"};
            case "minimax_mt":
                // 注意：MiniMax-M2.5 虽在 /models 列表里但已下线（调用会 404），不放进预设
                return new String[]{"MiniMax-M4-Highspeed", "MiniMax-M4", "MiniMax-M3.1-Flash",
                        "MiniMax-M3", "MiniMax-M2.7", "MiniMax-M2.7-highspeed", "DeepSeek-Flash"};
            case "groq_asr":
                return new String[]{"whisper-large-v3-turbo", "whisper-large-v3"};
            case "siliconflow_asr":
                return new String[]{"FunAudioLLM/SenseVoiceSmall"};
            case "openai_asr":
                return new String[]{"gpt-4o-mini-transcribe", "whisper-1"};
            default:
                return new String[0];
        }
    }

    /**
     * 下拉列表的完整选项（不含末尾的“自定义…”）。
     * 优先用从服务商拉到的实时列表（按字母排好），没有就用内置清单；再保证默认模型和当前模型都在列表里。
     */
    public static List<String> options(String providerId, String defaultModel,
                                       List<String> fetched, String current) {
        LinkedHashSet<String> set = new LinkedHashSet<String>();
        if (fetched != null && !fetched.isEmpty()) {
            List<String> sorted = new ArrayList<String>();
            for (String id : fetched) {
                if (id != null && !id.trim().isEmpty()) sorted.add(id.trim());
            }
            Collections.sort(sorted, String.CASE_INSENSITIVE_ORDER);
            set.addAll(sorted);
        } else {
            for (String preset : presets(providerId)) {
                if (preset != null && !preset.trim().isEmpty()) set.add(preset.trim());
            }
        }
        if (defaultModel != null && !defaultModel.trim().isEmpty()) set.add(defaultModel.trim());
        if (current != null && !current.trim().isEmpty()) set.add(current.trim());
        return new ArrayList<String>(set);
    }

    /** 把拉取到的模型列表整理成可存 SharedPreferences 的一行（换行分隔，去空去重，最多 200 条） */
    public static String encode(List<String> models) {
        if (models == null) return "";
        LinkedHashSet<String> set = new LinkedHashSet<String>();
        for (String id : models) {
            if (id == null) continue;
            String t = id.trim();
            if (!t.isEmpty() && !t.contains("\n")) set.add(t);
            if (set.size() >= 200) break;
        }
        StringBuilder sb = new StringBuilder();
        for (String id : set) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(id);
        }
        return sb.toString();
    }

    public static List<String> decode(String raw) {
        List<String> list = new ArrayList<String>();
        if (raw == null || raw.isEmpty()) return list;
        for (String token : raw.split("\n")) {
            String t = token.trim();
            if (!t.isEmpty() && !list.contains(t)) list.add(t);
        }
        return list;
    }
}
