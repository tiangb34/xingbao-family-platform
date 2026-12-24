package cn.xingbao.langchain;

import java.util.ArrayList;
import java.util.List;

/**
 * LangChain4j 版 Agent 的单次执行上下文（ThreadLocal 传递）。
 *
 * <p>为什么需要它？LangChain4j 的 {@code @Tool} 方法只能拿到 LLM 生成的参数，
 * 拿不到本次请求的 userId / 用户原始问题。而我们的安全护栏需要这两样东西：
 * <ul>
 *   <li>userId —— 工具层校验 childId 归属（第 4 层护栏）</li>
 *   <li>userMessage —— 写操作前扫描写入意图（第 3 层护栏）</li>
 * </ul>
 * 所以用 ThreadLocal 在进入 Agent 前放入，工具执行时取出，执行完必须 remove。
 *
 * <p>另外它顺便承担"执行轨迹 trace"的职责：LangChain4j 默认不暴露中间步骤，
 * 我们只能在每个 @Tool 里手动记一笔，效果等价于手写版的 trace。
 */
public final class AgentRunContext {

  /** 一条执行轨迹：type 取 think / tool / guard / final */
  public record Step(String type, String detail) {}

  /** 单次执行的上下文数据 */
  public static final class Context {
    public final Long userId;
    public final String userMessage;
    public final Long childId;
    public final List<Step> trace = new ArrayList<>();

    private Context(Long userId, String userMessage, Long childId) {
      this.userId = userId;
      this.userMessage = userMessage;
      this.childId = childId;
    }
  }

  private static final ThreadLocal<Context> HOLDER = new ThreadLocal<>();

  private AgentRunContext() {}

  /** 进入 Agent 前调用：绑定本次请求的 userId / 用户原话 / childId */
  public static void open(Long userId, String userMessage, Long childId) {
    HOLDER.set(new Context(userId, userMessage, childId));
  }

  /** 工具内部取上下文；未初始化时返回 null（调用方需兜底） */
  public static Context get() {
    return HOLDER.get();
  }

  /** 退出 Agent 后必须调用，防止线程复用导致串数据 */
  public static void close() {
    HOLDER.remove();
  }

  /** 记录一条执行轨迹（工具内部调用） */
  public static void addStep(String type, String detail) {
    Context ctx = HOLDER.get();
    if (ctx != null) {
      ctx.trace.add(new Step(type, detail));
    }
  }
}
