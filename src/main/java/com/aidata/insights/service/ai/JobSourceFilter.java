package com.aidata.insights.service.ai;

import java.util.regex.Pattern;

// 每次岗位回答独立使用一个过滤器，避免把模型模仿的来源清单再次发给前端。
final class JobSourceFilter {
    private static final Pattern HEADING = Pattern.compile(
            "[ \\t#*]*检索到的岗位[ \\t*：:]*\\r?", Pattern.MULTILINE);
    private final StringBuilder pending = new StringBuilder();
    private boolean inBody;
    private boolean inSources;

    // 仅暂存可能属于清单标题的行首，普通正文随当前 SSE 片段立即返回。
    String accept(String delta) {
        // 已经进入末尾来源区时，由 Java 统一生成后续清单。
        if (inSources) {
            return "";
        }
        StringBuilder output = new StringBuilder();
        for (int i = 0; i < delta.length(); i++) {
            char ch = delta.charAt(i);
            // 完整独立标题才算清单，避免截断“检索到的岗位中有两个……”。
            if (ch == '\n') {
                if (HEADING.matcher(pending).matches()) {
                    inSources = true;
                    pending.setLength(0);
                    break;
                }
                output.append(pending).append(ch);
                pending.setLength(0);
                inBody = false;
                continue;
            }
            // 已确认是正文的行无需再做正则判断。
            if (inBody) {
                output.append(ch);
                continue;
            }
            // 标题可能被拆到多个 SSE 片段，匹配失败且无法继续时释放暂存内容。
            pending.append(ch);
            var matcher = HEADING.matcher(pending);
            if (pending.length() > 64 || (!matcher.matches() && !matcher.hitEnd())) {
                output.append(pending);
                pending.setLength(0);
                inBody = true;
            }
        }
        return output.toString();
    }

    // 流结束时补发没有换行的正文，丢弃孤立的清单标题。
    String finish() {
        // 清空缓冲，防止重复发送。
        String tail = HEADING.matcher(pending).matches() ? "" : pending.toString();
        pending.setLength(0);
        return tail;
    }
}
