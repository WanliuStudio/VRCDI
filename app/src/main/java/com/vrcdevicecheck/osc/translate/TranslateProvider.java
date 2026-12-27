package com.vrcdevicecheck.osc.translate;

import com.vrcdevicecheck.osc.R;

/**
 * 云端服务商定义（只做云端 API，绝不本地部署模型）。
 *
 * ASR（语音转文字）与 MT（翻译）各自独立下拉选择，可以混搭。
 * 其中标了“免费”的服务商是 2026-12 核对过免费额度/免费接口的渠道：
 *  - 翻译：微软翻译免费接口（免 Key）、MyMemory（免 Key，可选邮箱提额）、微软 Azure 翻译 F0（200 万字符/月）、
 *          百度翻译（标准版 5 万字符/月，个人认证 100 万/月）、DeepL（老账户 Free 50 万字符/月）、
 *          硅基流动 / 智谱 / Groq / Gemini 等自带免费额度（以官网为准）。
 *  - 语音识别：硅基流动 SenseVoiceSmall（免费模型）、Groq Whisper（免费层）、微软 Azure 语音识别 F0（5 小时/月）。
 */
public final class TranslateProvider {

    /** DeepSeek 专用 ASR 端点：multipart file → {text} */
    public static final int PROTO_DEEPSEEK_ASR = 0;
    /** OpenAI 兼容 ASR 端点：/audio/transcriptions，multipart file + model → {text} */
    public static final int PROTO_OPENAI_ASR = 1;
    /** OpenAI 兼容 Chat Completions：/chat/completions */
    public static final int PROTO_OPENAI_CHAT = 2;
    /** DeepL 翻译 API：/v2/translate（非 OpenAI 兼容） */
    public static final int PROTO_DEEPL = 3;
    /** 微软 Edge 网页翻译免费接口（免 Key，非官方） */
    public static final int PROTO_MS_EDGE_FREE = 4;
    /** MyMemory 翻译记忆 API（免 Key，可选邮箱提额） */
    public static final int PROTO_MYMEMORY = 5;
    /** 微软 Azure 翻译 F0（Key 格式 region:key） */
    public static final int PROTO_AZURE_TRANSLATOR = 6;
    /** 百度翻译开放平台（Key 格式 appid:secret） */
    public static final int PROTO_BAIDU = 7;
    /** 微软 Azure 语音识别 F0（Key 格式 region:key，model 字段填识别语言） */
    public static final int PROTO_AZURE_SPEECH = 8;

    public final String id;
    public final String keyId;
    public final String label;
    public final int protocol;
    /** 默认 Base URL（不含结尾斜杠；自定义服务商为空，由用户填） */
    public final String baseUrl;
    /** 默认模型名（不需要模型的服务商为空；Azure 语音这里放识别语言） */
    public final String model;
    /** 是否必须由用户填写 Base URL / 模型名 */
    public final boolean custom;
    /** 是否在请求体里带 thinking:{type:disabled}（避免推理模型思考过慢） */
    public final boolean thinkingOff;
    /** 该服务商是否需要模型名 */
    public final boolean usesModel;
    /** Key 是否可留空（免 Key 的免费接口） */
    public final boolean keyOptional;
    /** 是否完全不需要显示 Key 输入框（纯免 Key 接口） */
    public final boolean keyHidden;
    /** Key 输入框的自定义提示（0 = 用默认多语言文案） */
    public final int keyHintRes;
    /** 模型输入框的自定义提示（0 = 用默认多语言文案） */
    public final int modelHintRes;

    private TranslateProvider(String id, String keyId, String label, int protocol,
                              String baseUrl, String model, boolean custom,
                              boolean thinkingOff, boolean usesModel,
                              boolean keyOptional, boolean keyHidden,
                              int keyHintRes, int modelHintRes) {
        this.id = id;
        this.keyId = keyId;
        this.label = label;
        this.protocol = protocol;
        this.baseUrl = baseUrl;
        this.model = model;
        this.custom = custom;
        this.thinkingOff = thinkingOff;
        this.usesModel = usesModel;
        this.keyOptional = keyOptional;
        this.keyHidden = keyHidden;
        this.keyHintRes = keyHintRes;
        this.modelHintRes = modelHintRes;
    }

    private static TranslateProvider req(String id, String keyId, String label, int protocol,
                                         String baseUrl, String model, boolean thinkingOff, boolean usesModel) {
        return new TranslateProvider(id, keyId, label, protocol, baseUrl, model, false,
                thinkingOff, usesModel, false, false, 0, 0);
    }

    private static TranslateProvider keyless(String id, String keyId, String label, int protocol,
                                             String baseUrl, int keyHintRes) {
        return new TranslateProvider(id, keyId, label, protocol, baseUrl, "", false,
                false, false, true, true, keyHintRes, 0);
    }

    /** 语音转文字（ASR）可选服务商 */
    public static final TranslateProvider[] ASR = {
            req("deepseek_asr", "deepseek", "DeepSeek", PROTO_DEEPSEEK_ASR,
                    "https://api.deepseek.com/v1", "", false, false),
            req("siliconflow_asr", "siliconflow", "硅基流动 SiliconFlow", PROTO_OPENAI_ASR,
                    "https://api.siliconflow.cn/v1", "FunAudioLLM/SenseVoiceSmall", false, true),
            req("groq_asr", "groq", "Groq", PROTO_OPENAI_ASR,
                    "https://api.groq.com/openai/v1", "whisper-large-v3-turbo", false, true),
            new TranslateProvider("azure_speech_asr", "azure_speech", "微软 Azure 语音识别（F0 免费）",
                    PROTO_AZURE_SPEECH, "https://{region}.stt.speech.microsoft.com", "zh-CN",
                    false, false, true, false, false,
                    R.string.translate_key_hint_azure_speech,
                    R.string.translate_model_hint_azure_speech),
            req("openai_asr", "openai", "OpenAI", PROTO_OPENAI_ASR,
                    "https://api.openai.com/v1", "gpt-4o-mini-transcribe", false, true),
            new TranslateProvider("custom_asr", "custom_asr", "自定义（OpenAI 兼容）", PROTO_OPENAI_ASR,
                    "", "", true, false, true, false, false, 0, 0),
    };

    /** 翻译（MT）可选服务商 */
    public static final TranslateProvider[] MT = {
            req("deepseek_mt", "deepseek", "DeepSeek", PROTO_OPENAI_CHAT,
                    "https://api.deepseek.com/v1", "deepseek-flash", true, true),
            keyless("msedge_mt", "msedge", "微软翻译（免费接口）", PROTO_MS_EDGE_FREE,
                    "https://edge.microsoft.com", R.string.translate_key_hint_no_key),
            new TranslateProvider("mymemory_mt", "mymemory", "MyMemory（免费）", PROTO_MYMEMORY,
                    "https://api.mymemory.translated.net", "", false, false, false, true, false,
                    R.string.translate_key_hint_mymemory, 0),
            req("dashscope_mt", "dashscope", "通义千问（阿里云百炼）", PROTO_OPENAI_CHAT,
                    "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-flash", false, true),
            req("zhipu_mt", "zhipu", "智谱 GLM", PROTO_OPENAI_CHAT,
                    "https://open.bigmodel.cn/api/paas/v4", "glm-4-flash", false, true),
            req("siliconflow_mt", "siliconflow", "硅基流动 SiliconFlow", PROTO_OPENAI_CHAT,
                    "https://api.siliconflow.cn/v1", "Qwen/Qwen2.5-7B-Instruct", false, true),
            req("moonshot_mt", "moonshot", "Kimi（月之暗面）", PROTO_OPENAI_CHAT,
                    "https://api.moonshot.cn/v1", "moonshot-v1-8k", false, true),
            req("volcengine_mt", "volcengine", "火山方舟（豆包）", PROTO_OPENAI_CHAT,
                    "https://ark.cn-beijing.volces.com/api/v3", "doubao-seed-2-2-turbo-261215", true, true),
            req("groq_mt", "groq", "Groq", PROTO_OPENAI_CHAT,
                    "https://api.groq.com/openai/v1", "openai/gpt-oss-20b", false, true),
            req("openai_mt", "openai", "OpenAI", PROTO_OPENAI_CHAT,
                    "https://api.openai.com/v1", "gpt-4o-mini", false, true),
            req("gemini_mt", "gemini", "Google Gemini", PROTO_OPENAI_CHAT,
                    "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-flash", false, true),
            req("antdigital_mt", "antdigital", "蚂蚁数科 MaaS（蚂蚁大模型平台）", PROTO_OPENAI_CHAT,
                    "https://maas-api.antdigital.com/v1", "deepseek-v4.1-flash-1214", false, true),
            req("scnet_mt", "scnet", "国家超算互联网（SCNet）", PROTO_OPENAI_CHAT,
                    "https://api.scnet.cn/api/llm/v1", "DeepSeek-V4.1-Flash-1017", false, true),
            req("opencode_mt", "opencode", "OpenCode Go（订阅套餐 API）", PROTO_OPENAI_CHAT,
                    "https://opencode.ai/inference/go/openai/v1", "deepseek-v4.1-flash", false, true),
            req("minimax_mt", "minimax", "MiniMax（MiniMax 开放平台）", PROTO_OPENAI_CHAT,
                    "https://api.minimaxi.com/v1", "MiniMax-M4-Highspeed", false, true),
            new TranslateProvider("deepl_mt", "deepl", "DeepL", PROTO_DEEPL,
                    "https://api.deepl.com", "", false, false, false, false, false, 0, 0),
            new TranslateProvider("azure_mt", "azure_translator", "微软 Azure 翻译（F0 免费）",
                    PROTO_AZURE_TRANSLATOR, "https://api.cognitive.microsofttranslator.com", "",
                    false, false, false, false, false,
                    R.string.translate_key_hint_azure, 0),
            new TranslateProvider("baidu_mt", "baidu", "百度翻译（免费额度）", PROTO_BAIDU,
                    "https://fanyi-api.baidu.com", "", false, false, false, false, false,
                    R.string.translate_key_hint_baidu, 0),
            new TranslateProvider("custom_mt", "custom_mt", "自定义（OpenAI 兼容）", PROTO_OPENAI_CHAT,
                    "", "", true, false, true, false, false, 0, 0),
    };

    public static final TranslateProvider DEFAULT_ASR = ASR[0];
    public static final TranslateProvider DEFAULT_MT = MT[0];

    /**
     * 是否是 AI 对话类服务商（OpenAI Chat Completions 协议），界面上会显示「思考模式」开关。
     * 具体发什么思考字段、支持哪些档位由 ThinkingAdapter 按平台 + 模型名适配；非对话类（DeepL/免费接口/百度等）不显示。
     */
    public boolean supportsThinking() {
        return protocol == PROTO_OPENAI_CHAT;
    }

    /** 备用方案固定使用的服务商（DeepSeek） */
    public static final String FALLBACK_ASR_ID = "deepseek_asr";
    public static final String FALLBACK_MT_ID = "deepseek_mt";

    /** 按 id 查找 ASR 服务商，找不到返回默认 */
    public static TranslateProvider findAsr(String id) {
        if (id != null) {
            for (TranslateProvider p : ASR) {
                if (p.id.equals(id)) return p;
            }
        }
        return DEFAULT_ASR;
    }

    /** 按 id 查找翻译服务商，找不到返回默认 */
    public static TranslateProvider findMt(String id) {
        if (id != null) {
            for (TranslateProvider p : MT) {
                if (p.id.equals(id)) return p;
            }
        }
        return DEFAULT_MT;
    }

    /** 把用户填的 Base URL 规范成不带结尾斜杠的形式 */
    public static String normalizeBaseUrl(String raw) {
        String s = raw == null ? "" : raw.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }
}
