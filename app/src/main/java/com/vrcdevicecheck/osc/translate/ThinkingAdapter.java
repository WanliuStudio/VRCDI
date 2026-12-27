package com.vrcdevicecheck.osc.translate;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 思考模式适配层（纯逻辑，无 Android 依赖，可跑 JVM 单测）。
 *
 * 各平台「开/关思考」和「思考强度」的参数并不统一：
 *  - DeepSeek：thinking:{type:enabled|disabled}，开启时 reasoning_effort = low/high/max（默认关思考）
 *  - 智谱 GLM-5.2：thinking.type + reasoning_effort(low/high/max)；GLM-5.3+/5.4 始终思考，只支持 reasoning_effort
 *  - Kimi K3：始终思考，只支持 reasoning_effort(low/high/max)；K2.5/K2.6：thinking.type；K2.7-code 全强制思考
 *  - 通义 Qwen3 / 蚂蚁 Ling：enable_thinking = true/false
 *  - 豆包 Seed 2.x：thinking.type + reasoning_effort(low/medium/high)
 *  - OpenAI GPT-5/6、gpt-oss、Gemini、Grok：reasoning_effort(low/medium/high)
 *
 * 玩家只需要选服务商、填 API Key、填模型名；这里按「服务商 + 模型名」决定发什么字段与档位。
 * 模型匹配不到时给出候选列表，DeepSeekClient 在服务端返回 400（参数不支持）时自动换下一种并记住。
 */
public final class ThinkingAdapter {

    /** 不发任何思考相关字段 */
    public static final int STYLE_NONE = 0;
    /** thinking.type=disabled + 开启时 reasoning_effort(low/high/max)，DeepSeek 官方 */
    public static final int STYLE_DEEPSEEK = 1;
    /** thinking.type=enabled/disabled，不带强度（GLM-4.5~5.1、Kimi K2.5/K2.6 等） */
    public static final int STYLE_TOGGLE = 2;
    /** thinking.type + 开启时 reasoning_effort(low/high/max)（GLM-5.2） */
    public static final int STYLE_TOGGLE_EFFORT_LHM = 3;
    /** thinking.type + 开启时 reasoning_effort(low/medium/high)（豆包 Seed 2.x） */
    public static final int STYLE_TOGGLE_EFFORT_OAI = 4;
    /** enable_thinking=true/false（Qwen3、Ling） */
    public static final int STYLE_ENABLE_THINKING = 5;
    /** 始终思考、只能调强度：reasoning_effort(low/high/max)；关闭思考时发最低档 low */
    public static final int STYLE_EFFORT_LHM = 6;
    /** 始终思考、只能调强度：reasoning_effort(low/medium/high)；关闭思考时发最低档 low */
    public static final int STYLE_EFFORT_OAI = 7;
    /** 始终思考、四档全支持：reasoning_effort 原样发 low/medium/high/max（MiniMax-M4 等）；关闭发 low */
    public static final int STYLE_EFFORT_ALL = 8;

    /** 通用档位（界面选择），顺序即界面顺序 */
    public static final String[] EFFORTS = {"low", "medium", "high", "max"};
    public static final String DEFAULT_EFFORT = "high";

    private ThinkingAdapter() {
    }

    /** 非法的档位统一回落到 high */
    public static String normalizeEffort(String effort) {
        String e = effort == null ? "" : effort.trim().toLowerCase(Locale.US);
        for (String item : EFFORTS) {
            if (item.equals(e)) return e;
        }
        return DEFAULT_EFFORT;
    }

    /** 映射到 low / high / max 三档平台（medium 并入 high） */
    static String mapLhm(String effort) {
        String e = normalizeEffort(effort);
        if ("low".equals(e)) return "low";
        if ("max".equals(e)) return "max";
        return "high";
    }

    /** 映射到 low / medium / high 三档平台（max 并入 high） */
    static String mapOai(String effort) {
        String e = normalizeEffort(effort);
        if ("low".equals(e)) return "low";
        if ("medium".equals(e)) return "medium";
        return "high";
    }

    /** 一次请求要合并进请求体的思考字段（null = 该字段不发） */
    public static final class Patch {
        public String thinkingType;
        public Boolean enableThinking;
        public String reasoningEffort;

        public boolean isEmpty() {
            return thinkingType == null && enableThinking == null && reasoningEffort == null;
        }
    }

    /**
     * 按风格生成字段。
     *
     * @param enabled 思考模式开关；对「只能调强度、关不掉思考」的模型（GLM-5.3+/Kimi K3/OpenAI 推理模型等），
     *                关闭时发最低档 low，尽量接近“不思考”的速度
     */
    public static Patch patch(int style, boolean enabled, String effort) {
        Patch p = new Patch();
        switch (style) {
            case STYLE_DEEPSEEK:
                p.thinkingType = enabled ? "enabled" : "disabled";
                if (enabled) p.reasoningEffort = mapLhm(effort);
                break;
            case STYLE_TOGGLE:
                p.thinkingType = enabled ? "enabled" : "disabled";
                break;
            case STYLE_TOGGLE_EFFORT_LHM:
                p.thinkingType = enabled ? "enabled" : "disabled";
                if (enabled) p.reasoningEffort = mapLhm(effort);
                break;
            case STYLE_TOGGLE_EFFORT_OAI:
                p.thinkingType = enabled ? "enabled" : "disabled";
                if (enabled) p.reasoningEffort = mapOai(effort);
                break;
            case STYLE_ENABLE_THINKING:
                p.enableThinking = Boolean.valueOf(enabled);
                break;
            case STYLE_EFFORT_LHM:
                p.reasoningEffort = enabled ? mapLhm(effort) : "low";
                break;
            case STYLE_EFFORT_OAI:
                p.reasoningEffort = enabled ? mapOai(effort) : "low";
                break;
            case STYLE_EFFORT_ALL:
                p.reasoningEffort = enabled ? normalizeEffort(effort) : "low";
                break;
            case STYLE_NONE:
            default:
                break;
        }
        return p;
    }

    /**
     * 给出该「服务商 + 模型」的候选风格列表（按优先级从高到低，末尾不一定是 NONE）。
     * 列表第一个是静态判断的主选；DeepSeekClient 遇到 400 参数错误时会依次尝试后面的候选并缓存命中的那个。
     */
    public static List<Integer> candidates(TranslateProvider p, String rawModel) {
        String pid = p == null ? "" : (p.id == null ? "" : p.id);
        String model = rawModel == null ? "" : rawModel.trim();
        if (model.isEmpty()) {
            if (p != null && p.model != null) model = p.model.trim();
        }
        List<Integer> list = new ArrayList<Integer>();

        // OpenCode Go 网关：统一 OpenAI 风格 reasoning_effort，再往下列表兜底
        if ("opencode_mt".equals(pid)) {
            add(list, STYLE_EFFORT_LHM, STYLE_EFFORT_OAI, STYLE_DEEPSEEK, STYLE_ENABLE_THINKING,
                    STYLE_TOGGLE, STYLE_NONE);
            return list;
        }
        // DeepSeek 官方：新版 flash / v4 支持 thinking + reasoning_effort；老的 reasoner / r1 不发参数
        if ("deepseek_mt".equals(pid)) {
            String dm = model.toLowerCase(Locale.US);
            if (dm.contains("reasoner") || dm.contains("r1") || dm.contains("distill")) {
                add(list, STYLE_NONE);
            } else {
                add(list, STYLE_DEEPSEEK);
            }
            return list;
        }
        if (model.isEmpty()) {
            add(list, STYLE_NONE);
            return list;
        }

        String m = model.toLowerCase(Locale.US);

        if (m.contains("deepseek")) {
            if (m.contains("r1") || m.contains("reasoner") || m.contains("distill")) {
                add(list, STYLE_NONE);
            } else {
                // 第三方托管的 DeepSeek V3.2/V4：先按官方 thinking.type，部分网关只认 reasoning_effort 或 enable_thinking
                add(list, STYLE_DEEPSEEK, STYLE_EFFORT_LHM, STYLE_ENABLE_THINKING, STYLE_NONE);
            }
            return list;
        }

        if (m.contains("glm")) {
            if (m.contains("glm-5.3") || m.contains("glm-5.4") || m.contains("glm-5-3") || m.contains("glm-5-4")) {
                // 强制思考，只支持 reasoning_effort：low/high/max
                add(list, STYLE_EFFORT_LHM, STYLE_NONE);
            } else if (m.contains("glm-5.2")) {
                add(list, STYLE_TOGGLE_EFFORT_LHM, STYLE_EFFORT_LHM, STYLE_NONE);
            } else if (m.contains("glm-5") || m.contains("glm-4.6") || m.contains("glm-4.7") || m.contains("glm-4.5")) {
                add(list, STYLE_TOGGLE, STYLE_NONE);
            } else {
                // GLM-4 老模型不支持深度思考参数
                add(list, STYLE_NONE);
            }
            return list;
        }

        if (m.contains("kimi") || m.contains("moonshot")) {
            if (m.contains("k3")) {
                // K3 系列始终思考，不支持 thinking 字段，用顶层 reasoning_effort
                add(list, STYLE_EFFORT_LHM, STYLE_NONE);
            } else if (m.contains("k2.7") || m.contains("k2-thinking")) {
                // 强制思考且没有强度参数
                add(list, STYLE_NONE);
            } else if (m.contains("k2.6") || m.contains("k2.5") || m.contains("k2-")) {
                add(list, STYLE_TOGGLE, STYLE_ENABLE_THINKING, STYLE_NONE);
            } else {
                // moonshot-v1 等老模型
                add(list, STYLE_NONE);
            }
            return list;
        }

        if (m.contains("qwen") || m.contains("qwq")) {
            if (m.contains("qwq") || m.contains("qwen2.") || m.contains("qwen2-")) {
                add(list, STYLE_NONE);
            } else if (m.contains("qwen3.6") || m.contains("qwen3.7") || m.contains("qwen3.8")
                    || m.contains("qwen4")) {
                add(list, STYLE_ENABLE_THINKING, STYLE_EFFORT_LHM, STYLE_NONE);
            } else {
                add(list, STYLE_ENABLE_THINKING, STYLE_NONE);
            }
            return list;
        }

        if (m.contains("lingdt") || m.contains("ling-") || m.contains("/ling") || m.startsWith("ling")
                || m.contains("ant-ling") || m.contains("ring-")) {
            if (m.contains("ring-")) {
                // Ring 推理模型：尝试传强度，不认识就退回不发
                add(list, STYLE_EFFORT_LHM, STYLE_NONE);
            } else if (m.contains("lingdt-2")) {
                add(list, STYLE_NONE);
            } else {
                add(list, STYLE_ENABLE_THINKING, STYLE_NONE);
            }
            return list;
        }

        if (m.contains("minimax")) {
            // MiniMax-M4 / M3.x（2026-12-27 官方平台实测 + 蚂蚁数科实测）：不能关思考，只认 reasoning_effort，
            // low/medium/high/max 四档都接受；若某旧模型不认 max，400 后降到 low/medium/high 档
            add(list, STYLE_EFFORT_ALL, STYLE_EFFORT_OAI, STYLE_EFFORT_LHM, STYLE_NONE);
            return list;
        }

        if (m.contains("doubao") || m.contains("seed-") || m.contains("seed_") || m.contains("coze-")) {
            if (m.contains("seedance") || m.contains("seedream") || m.contains("seededit")) {
                add(list, STYLE_NONE);
            } else {
                add(list, STYLE_TOGGLE_EFFORT_OAI, STYLE_TOGGLE, STYLE_NONE);
            }
            return list;
        }

        if (m.contains("gpt-oss") || m.contains("gpt-5") || m.contains("gpt-6") || m.contains("codex")
                || m.contains("grok") || startsWithO(m)) {
            add(list, STYLE_EFFORT_OAI, STYLE_NONE);
            return list;
        }

        if (m.contains("gemini")) {
            add(list, STYLE_EFFORT_OAI, STYLE_NONE);
            return list;
        }

        if (m.contains("claude") || m.contains("anthropic")) {
            // 这里只走 OpenAI Chat Completions 协议，Claude 的 thinking 走 Messages 协议，不发
            add(list, STYLE_NONE);
            return list;
        }

        // 未知模型：自定义/中转/新平台按常见字段依次试探（400 自动换下一个并记住）
        if (isGenericChatProvider(pid)) {
            add(list, STYLE_EFFORT_LHM, STYLE_EFFORT_OAI, STYLE_ENABLE_THINKING, STYLE_DEEPSEEK,
                    STYLE_TOGGLE, STYLE_NONE);
        } else {
            add(list, STYLE_NONE);
        }
        return list;
    }

    /**
     * 这些模型对 temperature 有固定要求（Kimi K3 只允许 1；Moonshot K2.x 思考模式固定 1；OpenAI o 系/GPT-5+/Codex 不支持自定义温度），
     * 一律不传 temperature，用模型默认值，避免 400。
     */
    public static boolean omitTemperature(String model) {
        String m = model == null ? "" : model.trim().toLowerCase(Locale.US);
        if (m.isEmpty()) return false;
        if (m.contains("kimi") || m.contains("moonshot")) return true;
        if (m.contains("gpt-oss")) return false;
        if (m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4")
                || m.contains("/o1") || m.contains("/o3") || m.contains("/o4")) return true;
        return m.contains("gpt-5") || m.contains("gpt-6") || m.contains("codex");
    }

    /** 判断候选风格是否支持：界面用来在「试过都不支持」时隐藏开关 */
    public static boolean anyRealStyle(List<Integer> candidates) {
        if (candidates == null) return false;
        for (Integer i : candidates) {
            if (i != null && i != STYLE_NONE) return true;
        }
        return false;
    }

    private static boolean startsWithO(String m) {
        return m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4")
                || m.contains("/o1") || m.contains("/o3") || m.contains("/o4");
    }

    private static boolean isGenericChatProvider(String pid) {
        return "custom_mt".equals(pid) || "siliconflow_mt".equals(pid)
                || "antdigital_mt".equals(pid) || "scnet_mt".equals(pid);
    }

    private static void add(List<Integer> list, int... styles) {
        for (int style : styles) {
            if (!list.contains(style)) list.add(style);
        }
    }
}
