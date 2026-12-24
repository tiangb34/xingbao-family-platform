package cn.xingbao.langchain;

import cn.xingbao.service.AgentTools;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * LangChain4j 版 Agent 的工具集（对比手写版 AgentTools）。
 *
 * <p>设计原则：<b>不重复实现业务逻辑，只做"适配"</b>。
 * 每个 {@code @Tool} 方法都转调 {@link AgentTools#invoke}，
 * 因此手写版的第 4 层护栏（childId 归属校验）自动复用，两套 Agent 走的是同一套工具实现。
 *
 * <p>与手写版的差异：
 * <ul>
 *   <li>手写版：自己拼 JSON Schema（{@code toolDefinitions()}），自己 switch 路由</li>
 *   <li>LangChain4j：用 {@code @Tool} 注解自动生成 Schema，框架按方法名反射调用</li>
 * </ul>
 * 换句话说：<b>同样的 5 个能力，换了两种"注册方式"</b>。
 */
@Component
public class LangChain4jTools {

  private static final Logger log = LoggerFactory.getLogger(LangChain4jTools.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  /**
   * 写入意图关键词，与手写版 AgentService.hasWriteIntent 保持一致。
   * 这是第 3 层护栏在 LangChain4j 版本里的落点——框架不会替你做业务安全，必须自己补。
   */
  private static final String[] WRITE_KEYWORDS = {
    "创建", "加入", "保存", "加到", "加上", "帮我做", "帮我加上",
    "帮我创建", "帮我加入", "帮我保存", "保存到", "存到", "写入",
    "add", "create", "save", "include", "加到计划", "加入计划"
  };

  private final AgentTools agentTools;

  public LangChain4jTools(AgentTools agentTools) {
    this.agentTools = agentTools;
  }

  // ─────────────────────────────────────────────────────────────
  // 5 个工具：注解即 Schema，description 就是"给 LLM 看的说明书"
  // ─────────────────────────────────────────────────────────────

  @Tool("获取孩子档案摘要（昵称、性别、年龄、干预年限）。在给出任何干预建议前先调用，了解基础情况。")
  public String getChildProfile(@P("childId") Long childId) {
    return delegate("get_child_profile", childArgs(childId));
  }

  @Tool("列出孩子当前正在执行的训练任务，用于避免推荐重复内容。")
  public String listTrainingTasks(@P("childId") Long childId) {
    return delegate("list_training_tasks", childArgs(childId));
  }

  @Tool("知识库语义搜索，返回与查询最相关的干预方法摘要。查询词请具体，例如“4岁语言发育迟缓家庭训练”。")
  public String searchKnowledge(@P("query") String query) {
    ObjectNode args = MAPPER.createObjectNode();
    if (query != null) args.put("query", query);
    return delegate("search_knowledge", args);
  }

  @Tool("最近 N 天成长记录汇总（按训练类型统计次数与总时长），用于评估干预执行情况。days 默认 7。")
  public String getGrowthSummary(@P("childId") Long childId, @P("days") Integer days) {
    ObjectNode args = childArgs(childId);
    if (days != null && days > 0) args.put("days", days);
    return delegate("get_growth_summary", args);
  }

  @Tool("批量创建训练任务并写入数据库。⚠️ 只有当用户明确要求“创建/加入/保存”任务时才调用；"
      + "如果用户只是想看看计划，绝对不要调用。")
  public String createTrainingTasks(@P("childId") Long childId,
                                    @P("tasks") List<TaskDraft> tasks) {
    // ── 第 3 层护栏：写操作运行时硬检查 ─────────────────────────
    // 不信任 LLM 的意图判断，用用户原始消息再次确认；没有写入意图就拒绝，
    // 并把拒绝原因作为工具结果返回，让 LLM 感知到"被拒绝"后改为只输出建议。
    AgentRunContext.Context ctx = AgentRunContext.get();
    String userMessage = ctx == null ? null : ctx.userMessage;
    if (!hasWriteIntent(userMessage)) {
      log.warn("[LC4j] 拒绝写操作：用户消息无写入意图，userMessage={}", userMessage);
      AgentRunContext.addStep("guard", "拒绝写操作：用户未明确要求创建");
      return "{\"error\": \"写操作被拒绝：用户未明确要求创建训练任务。请只输出干预计划建议，不要调用 create_training_tasks。\"}";
    }

    ObjectNode args = childArgs(childId);
    ArrayNode arr = args.putArray("tasks");
    if (tasks != null) {
      for (TaskDraft t : tasks) {
        ObjectNode item = arr.addObject();
        if (t.title() != null) item.put("title", t.title());
        if (t.category() != null) item.put("category", t.category());
        if (t.dailyTarget() != null) item.put("dailyTarget", t.dailyTarget());
        if (t.dailyUnit() != null) item.put("dailyUnit", t.dailyUnit());
      }
    }
    return delegate("create_training_tasks", args);
  }

  /** 训练任务草稿：LangChain4j 会按这个 record 的字段自动生成 JSON Schema */
  public record TaskDraft(String title, String category, Double dailyTarget, String dailyUnit) {}

  // ─────────────────────────────────────────────────────────────
  // 内部工具方法
  // ─────────────────────────────────────────────────────────────

  /**
   * 统一委派给手写版 AgentTools.invoke。
   * 好处：两套 Agent 共享同一份工具实现 + 同一套第 4 层归属校验，不会出现"两套逻辑各写一遍"的分叉。
   */
  private String delegate(String toolName, ObjectNode args) {
    AgentRunContext.Context ctx = AgentRunContext.get();
    Long userId = ctx == null ? null : ctx.userId;
    try {
      String result = agentTools.invoke(toolName, args, userId);
      log.info("[LC4j] 工具 {} 返回: {}", toolName, truncate(result, 150));
      AgentRunContext.addStep("tool", toolName + " → " + truncate(result, 200));
      return result;
    } catch (Exception e) {
      // 工具异常不往外崩，包成 JSON 让 LLM 自己决策（与手写版行为一致）
      log.warn("[LC4j] 工具 {} 执行失败: {}", toolName, e.getMessage());
      return "{\"error\": \"tool execution failed: " + escapeJson(e.getMessage()) + "\"}";
    }
  }

  private ObjectNode childArgs(Long childId) {
    ObjectNode args = MAPPER.createObjectNode();
    if (childId != null) args.put("childId", childId);
    return args;
  }

  private boolean hasWriteIntent(String userMessage) {
    if (userMessage == null || userMessage.isBlank()) return false;
    String lower = userMessage.toLowerCase();
    for (String kw : WRITE_KEYWORDS) {
      if (lower.contains(kw.toLowerCase())) return true;
    }
    return false;
  }

  private static String truncate(String s, int max) {
    if (s == null) return "null";
    return s.length() <= max ? s : s.substring(0, max) + "...";
  }

  private static String escapeJson(String s) {
    return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
  }
}
