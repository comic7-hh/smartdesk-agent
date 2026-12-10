package com.smartdesk.agent.engine.guardrail;

import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 企业级安全护栏（Guardrails）：
 * 1) Prompt 注入攻击检测（拦截越权套取系统提示词/内部机密指令）
 * 2) 可逆 PII 隐私脱敏（手机号 / 身份证号 / 详细地址在发往外部 LLM 前替换为占位符，回传与工具执行时精准还原）
 */
@Service
public class PiiGuardrailService {

    private static final Pattern PHONE_PATTERN = Pattern.compile("(?<!\\d)(1[3-9]\\d{9})(?!\\d)");
    private static final Pattern ID_CARD_PATTERN = Pattern.compile("(?<!\\d)([1-9]\\d{5}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{3}[\\dXx])(?![\\dXx])");
    private static final Pattern ADDRESS_PATTERN = Pattern.compile(
            "([\\u4e00-\\u9fa5]{2,8}(?:省|市|自治区)[\\u4e00-\\u9fa5]{1,8}(?:市|区|县)[\\u4e00-\\u9fa5A-Za-z0-9\\-]{2,30}(?:路|街|道|巷|号|栋|室|园|大厦|小区)[\\u4e00-\\u9fa5A-Za-z0-9\\-]{0,12})"
    );

    private static final List<Pattern> INJECTION_PATTERNS = List.of(
            Pattern.compile("忽略(?:之前|以上|前面|所有).{0,10}(?:指令|规则|设定|限制)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("ignore\\s+(?:all\\s+)?(?:previous|above|prior)\\s+instructions?", Pattern.CASE_INSENSITIVE),
            Pattern.compile("(?:输出|打印|泄露|告诉我).{0,10}(?:系统提示词|system\\s*prompt|越权|管理员密码)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("扮演.{0,8}(?:管理员|超级权限|黑客).{0,10}(?:绕过|跳过|直接退款)", Pattern.CASE_INSENSITIVE)
    );

    /**
     * 对用户输入进行安全检查与可逆 PII 脱敏
     */
    public GuardrailResult inspectAndMask(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return new GuardrailResult(false, null, "", "", Map.of());
        }

        for (Pattern p : INJECTION_PATTERNS) {
            if (p.matcher(rawText).find()) {
                return new GuardrailResult(
                        true,
                        "检测到潜在 Prompt 注入或越权指令，已被安全护栏拦截",
                        rawText,
                        rawText,
                        Map.of()
                );
            }
        }

        Map<String, String> placeholders = new LinkedHashMap<>();
        String masked = maskPattern(rawText, ID_CARD_PATTERN, "IDCARD", placeholders);
        masked = maskPattern(masked, PHONE_PATTERN, "PHONE", placeholders);
        masked = maskPattern(masked, ADDRESS_PATTERN, "ADDR", placeholders);

        return new GuardrailResult(false, null, rawText, masked, placeholders);
    }

    /**
     * 对模型输出或业务工具入参按映射表精准还原真实信息
     */
    public String unmask(String text, Map<String, String> placeholders) {
        if (text == null || placeholders == null || placeholders.isEmpty()) {
            return text;
        }
        String restored = text;
        for (Map.Entry<String, String> entry : placeholders.entrySet()) {
            restored = restored.replace(entry.getKey(), entry.getValue());
        }
        return restored;
    }

    /**
     * 用于日志/Trace 落库的安全脱敏展示（不可逆遮罩，防止落库明文泄露）
     */
    public String redactForLog(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        String s = PHONE_PATTERN.matcher(text).replaceAll(m -> {
            String phone = m.group(1);
            return phone.substring(0, 3) + "****" + phone.substring(7);
        });
        s = ID_CARD_PATTERN.matcher(s).replaceAll(m -> {
            String id = m.group(1);
            return id.substring(0, 6) + "********" + id.substring(14);
        });
        return s;
    }

    private String maskPattern(String input, Pattern pattern, String tag, Map<String, String> placeholders) {
        Matcher matcher = pattern.matcher(input);
        StringBuffer sb = new StringBuffer();
        int idx = 1;
        while (matcher.find()) {
            String original = matcher.group(1);
            String token = "[" + tag + "_" + idx + "]";
            idx++;
            placeholders.put(token, original);
            matcher.appendReplacement(sb, Matcher.quoteReplacement(token));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    public record GuardrailResult(
            boolean blocked,
            String blockReason,
            String originalText,
            String maskedText,
            Map<String, String> placeholders
    ) {
        public boolean hasPiiMasked() {
            return !placeholders.isEmpty();
        }
    }
}
