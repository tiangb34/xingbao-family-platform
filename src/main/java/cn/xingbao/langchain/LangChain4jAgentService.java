package cn.xingbao.langchain;

import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * LangChain4j 版 Agent（对比手写版 AgentService）。
 *
 * <p>核心差异：手写版里我们写了 ~150 行 ReAct 循环（while + 解析 tool_calls + 回填 tool 消息），
 * 这里全部交给框架 {@link AiServices}。我们只需要：
 * <ol>
 *   <li>声明一个接口 + {@code @SystemMessage}</li>
 *   <li>把带 {@code @Tool} 注解的工具对象注册进去</li>
 *   <li>调 {@code assistant.chat(...)} 一行发起</li>
 * </ol>
 *
 * <p><b>但框架只保证"循环能跑通"，不保证业务安全</b>：
 * 第 3 层（写意图检查）在 {@link LangChain4jTools} 的写工具里，
 * 第 4 层（childId 归属）由被复用的 {@code AgentTools.invoke} 保证，
 * 第 1、2 层仍在 Controller 里。所以护栏一个都没少，只是落点换了位置。
 */
@Service
public class LangChain4jAgentService {

  /**
   * LangChain4j 的声明式 Agent 接口。
   * 框架会在运行时生成代理：自动注入 system message、自动执行 工具调用循环。
   */
  public interface Assistant {

    @SystemMessage("""
      你是星宝家庭互助平台的干预计划推荐助手，帮助自闭症儿童家长制定居家干预计划。

      【工作流程】
      1. 先用 getChildProfile 了解孩子基础情况
      2. 用 listTrainingTasks 查已有任务，避免重复推荐
      3. 用 getGrowthSummary 评估最近执行情况
      4. 用 searchKnowledge 检索匹配的干预方法
      5. 综合以上信息，输出个性化计划

      【工具使用原则】
      - 信息足够时立刻输出最终计划，不要无意义地反复调用工具
      - createTrainingTasks 是写操作：只有用户明确要求"创建/加入/保存"时才调用
      - 用户只是咨询建议时，绝对不要写入数据库

      【安全边界】
      - 建议仅供家庭参考，不构成医疗诊断
      - 不输出药物相关内容

      【输出格式】最终回答必须是严格 JSON，不要包裹 markdown 代码块：
      {
        "planSummary": "一句话概括核心目标",
        "dailySchedule": [
          { "time": "上午", "task": "训练名", "details": "步骤和时长" }
        ],
        "weeklyFocus": ["本周重点1", "本周重点2"],
        "tools": ["推荐教具1", "推荐教具2"],
        "notes": "给家长的温馨提示"
      }
      注意：weeklyFocus、tools 必须是纯字符串数组，禁止输出对象。
      """)
    String chat(@UserMessage String userMessage);
  }

  private final Assistant assistant;

  public LangChain4jAgentService(LangChain4jTools tools,
                                 @Value("${ai.doubao.api-key}") String apiKey,
                                 @Value("${ai.doubao.url}") String chatUrl,
                                 @Value("${ai.doubao.model}") String modelName) {
    // 配置里是完整地址 .../api/v3/chat/completions；
    // LangChain4j 需要的是 baseUrl（不含 /chat/completions），这里做一次裁剪
    String baseUrl = chatUrl.endsWith("/chat/completions")
      ? chatUrl.substring(0, chatUrl.length() - "/chat/completions".length())
      : chatUrl;

    OpenAiChatModel chatModel = OpenAiChatModel.builder()
      .baseUrl(baseUrl)
      .apiKey(apiKey)
      .modelName(modelName)
      .temperature(0.7)
      .timeout(Duration.ofSeconds(120))
      .build();

    // 框架内部会自动跑"思考 → 调工具 → 回填 → 再思考"的循环，
    // 对应手写版 AgentService.generatePlan() 里的 while 循环
    this.assistant = AiServices.builder(Assistant.class)
      .chatModel(chatModel)
      .tools(tools)
      .build();
  }

  /**
   * 生成干预计划（LangChain4j 版）
   *
   * @param childId     孩子档案 ID
   * @param userId      当前用户 ID（供工具层做归属校验）
   * @param userMessage 用户原始诉求（供写操作护栏扫描写入意图）
   */
  public Result generatePlan(Long childId, Long userId, String userMessage) {
    AgentRunContext.open(userId, userMessage, childId);
    try {
      // 把 childId 塞进用户消息，让 LLM 知道当前在给谁做计划；
      // 工具调用的参数由框架从对话中自动提取，不需要我们拼 JSON
      String message = "当前 childId=" + childId + "。用户诉求：" + userMessage;
      String answer = assistant.chat(message);

      AgentRunContext.Context ctx = AgentRunContext.get();
      List<AgentRunContext.Step> trace = ctx == null ? new ArrayList<>() : new ArrayList<>(ctx.trace);
      trace.add(new AgentRunContext.Step("final", truncate(answer, 300)));
      return new Result(answer, trace);
    } finally {
      // 线程池复用线程，不清理会导致下一个请求读到上一个请求的 userId
      AgentRunContext.close();
    }
  }

  /** 执行结果：最终答案 + 工具执行轨迹 */
  public record Result(String answer, List<AgentRunContext.Step> trace) {}

  private static String truncate(String s, int max) {
    if (s == null) return "null";
    return s.length() <= max ? s : s.substring(0, max) + "...";
  }
}
