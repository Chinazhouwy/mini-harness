package com.chinazhouwy.feishubot.bot;

import io.agentscope.core.message.SystemMessage;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.GenerateOptions;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/** Single inference with anonymous risk bands only. No chat memory, profile or tools. */
@Component
public final class PortfolioReview {
    private final AiConfig.TaskModels models;

    PortfolioReview(AiConfig.TaskModels models) {
        this.models = models;
    }

    public String review(String bands) {
        if (!(models.chat() instanceof TaskModel route)) throw new IllegalStateException("未配置分析路由");
        var turn = new TaskModel.Turn("", ConcurrentHashMap.newKeySet());
        String text = route.stream(List.of(new SystemMessage("""
                按独立资金池匿名风险档位，用中文给出最值得核查的两项风险及理由，限150字。
                引用池号。只分析已提供的快照。缺成本不能当零，不跨池抵亏，未重估不表示停牌。
                不编造产品、价格、时间、收益或交易，不给买卖指令。"""),
                new UserMessage(bands)), List.of(), GenerateOptions.builder().build())
                .flatMapIterable(response -> response.getContent()).ofType(TextBlock.class)
                .map(TextBlock::getText).collect(Collectors.joining())
                .contextWrite(ctx -> ctx.put(TaskModel.Turn.class, turn)).block(Duration.ofSeconds(60));
        if (text == null || text.isBlank()) throw new IllegalStateException("分析回复为空");
        return "模型 · " + ReplyModelMiddleware.goLabel(route.actualName(turn)) + "\n──────────\n" + text;
    }
}
