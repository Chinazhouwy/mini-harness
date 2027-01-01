package com.chinazhouwy.feishubot.tool;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class FinanceWebToolsTest {
    @Test void preservesSourceAndRemovesHighlightMarkup() throws IOException {
        String data = """
                callback({"code":0,"result":{"cmsArticle":[{"code":"202612193959727055",
                "title":"<em>交易</em>拥挤度","mediaName":"财联社","date":"2026-12-19","content":"摘要"}]}})""";
        assertThat(FinanceWebTools.results(data)).contains("交易拥挤度","财联社","2026-12-19",
                "https://finance.eastmoney.com/a/202612193959727055.html","摘要").doesNotContain("<em>");
    }

    @Test void distinguishesNoResultsFromBadResponse() throws IOException {
        assertThat(FinanceWebTools.results("callback({\"code\":0,\"result\":{\"cmsArticle\":[]}})")).contains("未找到");
        for (String invalid : new String[]{"<html/>","callback({\"code\":1})","callback({})"}) {
            assertThatThrownBy(() -> FinanceWebTools.results(invalid)).isInstanceOf(IOException.class);
        }
    }

    @Test void onlyAppendMissingLinksInCurrentTurn() {
        var sources = new FinanceWebTools.Sources();
        String url = "https://finance.eastmoney.com/a/202612193959727055.html";
        sources.record(url);
        sources.record(url);
        assertThat(sources.appendTo("定义")).containsOnlyOnce(url);
        assertThat(sources.appendTo(url)).isEqualTo(url);
        assertThat(new FinanceWebTools.Sources().appendTo("下一轮")).isEqualTo("下一轮");
    }

    @Test void rejectsOffsiteUrlsAndPrivateIdentifiersBeforeNetwork() {
        var tools = new FinanceWebTools();
        for (var url : new String[]{"http://localhost","https://finance.eastmoney.com/a/202612193959727055.html?x=1",
                "https://finance.eastmoney.com.example.org/a/202612193959727055.html"}) {
            assertThat(tools.fetch(null,url,null).getOutput().toString()).contains("仅限");
        }
        assertThat(tools.search("13800000000",null).getOutput().toString()).contains("只允许");
    }
}
