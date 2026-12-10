package com.smartdesk.agent.rag.chunking;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 结构化语义分块器：
 * 1) 优先按 Markdown 标题（# / ## / ###）切分章节，并将标题前缀注入每个切片，避免断章取义；
 * 2) 章节内部按段落累加，超出 maxChars 时按句末标点平滑切分并保留 overlapChars 重叠窗口。
 */
@Component
public class MarkdownHeadingChunker {

    private static final Pattern HEADING_PATTERN = Pattern.compile("^(#{1,4})\\s+(.+)$");
    private static final int DEFAULT_MAX_CHARS = 380;
    private static final int DEFAULT_OVERLAP_CHARS = 60;

    public List<String> chunk(String docTitle, String content) {
        return chunk(docTitle, content, DEFAULT_MAX_CHARS, DEFAULT_OVERLAP_CHARS);
    }

    public List<String> chunk(String docTitle, String content, int maxChars, int overlapChars) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        List<Section> sections = splitByHeadings(docTitle, content);
        List<String> results = new ArrayList<>();

        for (Section section : sections) {
            String prefix = buildSectionPrefix(docTitle, section.heading());
            String body = section.body().trim();
            if (body.isEmpty()) {
                continue;
            }
            if (prefix.length() + body.length() <= maxChars) {
                results.add(prefix + body);
            } else {
                int bodyBudget = Math.max(100, maxChars - prefix.length());
                List<String> subChunks = splitWithOverlap(body, bodyBudget, Math.min(overlapChars, bodyBudget / 3));
                for (String sub : subChunks) {
                    results.add(prefix + sub);
                }
            }
        }
        return results;
    }

    private List<Section> splitByHeadings(String docTitle, String content) {
        String[] lines = content.replace("\r\n", "\n").split("\n");
        List<Section> sections = new ArrayList<>();
        String currentHeading = docTitle == null ? "" : docTitle.trim();
        StringBuilder buf = new StringBuilder();

        for (String rawLine : lines) {
            String line = rawLine.trim();
            Matcher m = HEADING_PATTERN.matcher(line);
            if (m.matches()) {
                if (!buf.isEmpty()) {
                    sections.add(new Section(currentHeading, buf.toString()));
                    buf.setLength(0);
                }
                currentHeading = m.group(2).trim();
            } else {
                buf.append(rawLine).append('\n');
            }
        }
        if (!buf.isEmpty()) {
            sections.add(new Section(currentHeading, buf.toString()));
        }
        return sections;
    }

    private List<String> splitWithOverlap(String text, int maxLen, int overlap) {
        List<String> chunks = new ArrayList<>();
        int start = 0;
        int total = text.length();

        while (start < total) {
            int end = Math.min(start + maxLen, total);
            if (end < total) {
                int breakPos = findNaturalBreak(text, start, end);
                if (breakPos > start + maxLen / 2) {
                    end = breakPos;
                }
            }
            String piece = text.substring(start, end).trim();
            if (!piece.isEmpty()) {
                chunks.add(piece);
            }
            if (end >= total) {
                break;
            }
            start = Math.max(start + 1, end - overlap);
        }
        return chunks;
    }

    private int findNaturalBreak(String text, int start, int end) {
        for (int i = end - 1; i > start; i--) {
            char c = text.charAt(i);
            if (c == '\n' || c == '。' || c == '！' || c == '？' || c == ';' || c == '；') {
                return i + 1;
            }
        }
        return end;
    }

    private String buildSectionPrefix(String docTitle, String heading) {
        if (docTitle == null || docTitle.isBlank()) {
            return heading.isBlank() ? "" : "【" + heading + "】\n";
        }
        if (heading.isBlank() || heading.equals(docTitle.trim())) {
            return "【" + docTitle.trim() + "】\n";
        }
        return "【" + docTitle.trim() + " / " + heading + "】\n";
    }

    private record Section(String heading, String body) {
    }
}
