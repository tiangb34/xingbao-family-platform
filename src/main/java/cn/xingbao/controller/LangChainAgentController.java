package cn.xingbao.controller;

import cn.xingbao.common.ApiResponse;
import cn.xingbao.langchain.LangChain4jAgentService;
import cn.xingbao.repo.ChildRepository;
import cn.xingbao.service.PrivacyService;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * LangChain4j 版 Agent 控制器（与手写版 AgentController 并存的"第二套实现"）。
 *
 * <p>目的：同一个业务问题，用两种 Agent 模式跑，方便对比学习：
 * <ul>
 *   <li>手写版：POST /api/v1/agent/plan      → AgentController + AgentService</li>
 *   <li>框架版：POST /api/v1/agent-lc/plan   → 本控制器 + LangChain4jAgentService</li>
 * </ul>
 *
 * <p>安全护栏的第 1、2 层与手写版完全一致（归属校验 + 隐私同意），
 * 框架替换的只是"ReAct 循环"那一层，安全边界不受影响。
 */
@RestController
@RequestMapping("/api/v1/agent-lc")
public class LangChainAgentController {

  private final LangChain4jAgentService langChainAgentService;
  private final ChildRepository childRepo;
  private final PrivacyService privacyService;

  public LangChainAgentController(LangChain4jAgentService langChainAgentService,
                                  ChildRepository childRepo,
                                  PrivacyService privacyService) {
    this.langChainAgentService = langChainAgentService;
    this.childRepo = childRepo;
    this.privacyService = privacyService;
  }

  @PostMapping("/plan")
  public ApiResponse<Map<String, Object>> generatePlan(@RequestBody PlanRequest request) {
    // ── 安全护栏第 1 层：childId 必须属于当前用户（与手写版同一套逻辑）──
    var child = childRepo.findById(request.childId())
      .orElseThrow(() -> new IllegalArgumentException("孩子档案不存在 childId=" + request.childId()));
    if (!child.getUserId().equals(request.userId())) {
      throw new IllegalArgumentException("无权访问该档案");
    }

    // ── 安全护栏第 2 层：敏感信息访问需隐私同意 ──
    privacyService.requireSensitiveConsent(request.userId());

    // 第 3、4 层护栏在工具内部（写意图检查 + childId 归属复核），随工具实现一起复用
    var result = langChainAgentService.generatePlan(
      request.childId(), request.userId(), request.userMessage());

    return ApiResponse.ok(Map.of(
      "mode", "langchain4j",
      "plan", result.answer(),
      "toolCalls", result.trace().stream().filter(s -> "tool".equals(s.type())).count(),
      "trace", result.trace()
    ));
  }

  public record PlanRequest(Long childId, Long userId, String userMessage) {}
}
