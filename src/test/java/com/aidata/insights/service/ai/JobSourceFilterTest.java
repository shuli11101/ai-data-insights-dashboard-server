package com.aidata.insights.service.ai;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class JobSourceFilterTest {
    // 标题被拆到任意两个片段时，模型清单都不能进入正文。
    @Test
    void filtersEverySplitPosition() {
        // 同时覆盖加粗标题、纯文本标题和带冒号的 Markdown 标题。
        for (String heading : new String[]{"**检索到的岗位**", "检索到的岗位", "### 检索到的岗位："}) {
            String text = "推荐 Python。\n" + heading + "\r\n- 岗位 #1\n- 岗位 #2";
            // 逐个尝试分割点，包括整段一次到达的情况。
            for (int i = 0; i <= text.length(); i++) {
                var filter = new JobSourceFilter();
                String body = filter.accept(text.substring(0, i)) + filter.accept(text.substring(i)) + filter.finish();
                assertThat(body).isEqualTo("推荐 Python。\n");
            }
        }
    }

    // 句子包含相同文字时仍然完整发送，普通正文无需等到换行。
    @Test
    void preservesNormalSentencesAndPartialTail() {
        // 模拟同一标题前缀在下个片段变成普通句子。
        var filter = new JobSourceFilter();
        assertThat(filter.accept("正常正文\n检索到的岗位")).isEqualTo("正常正文\n");
        assertThat(filter.accept("中有两个符合条件。\n检索")).isEqualTo("检索到的岗位中有两个符合条件。\n");
        assertThat(filter.finish()).isEqualTo("检索");
    }

    // 每个回答维护独立状态，结束时不输出孤立标题。
    @Test
    void isolatesStreams() {
        // 第一个回答已进入清单，第二个回答仍应正常输出。
        var first = new JobSourceFilter();
        var second = new JobSourceFilter();
        assertThat(first.accept("检索到的岗位\n- 岗位 #1")).isEmpty();
        assertThat(second.accept("另一个回答\n**检索到的岗位**")).isEqualTo("另一个回答\n");
        assertThat(second.finish()).isEmpty();
        assertThat(first.accept("- 岗位 #2")).isEmpty();
    }
}
