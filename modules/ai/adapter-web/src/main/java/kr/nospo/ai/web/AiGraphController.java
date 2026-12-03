package kr.nospo.ai.web;

import io.swagger.v3.oas.annotations.Operation;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import kr.nospo.ai.application.AiBookContext.Position;
import kr.nospo.ai.application.AiGraphs;
import kr.nospo.ai.application.AiQuestions.Page;
import kr.nospo.support.ApiResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@Tag(name = "AI 도서 관계도")
@SecurityRequirement(name = "bearerAuth")
class AiGraphController {
    private final AiGraphs graphs;

    AiGraphController(AiGraphs graphs) {
        this.graphs = graphs;
    }

    record GraphRequest(UUID bookId, AiQuestionController.RequestedPosition position, UUID regenerateFromGraphId) {}
    record GraphAccepted(UUID jobId, Position appliedPosition, int wikiVersion, int cost, String status) {}
    record GraphResult(UUID graphId, UUID bookId, Position generatedPosition, int wikiVersion, Instant createdAt,
                  Position currentPosition, boolean positionMatches, boolean regenerationRequired,
                  List<AiGraphs.Node> nodes, List<AiGraphs.Edge> edges, List<AiGraphs.Citation> citations) {}

    @PostMapping("/ai/graphs")
    @Operation(summary = "AI 관계도 생성·재생성", description = "현재 진도에서 공개된 위키를 고정하고 관계도 작업을 접수합니다. UUID Idempotency-Key가 필요합니다.")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ApiResponse<GraphAccepted> submit(@AuthenticationPrincipal Jwt jwt, @RequestHeader("Idempotency-Key") UUID key,
            @RequestBody GraphRequest input) {
        var graph = graphs.submit(AiQuestionController.member(jwt), key, input.bookId(),
                input.position() == null ? null : input.position().parse(), input.regenerateFromGraphId());
        return ApiResponse.of(new GraphAccepted(graph.job(), graph.position(), graph.version(), 1, graph.publicStatus()));
    }

    @GetMapping("/ai/graphs/{graphId}")
    @Operation(summary = "AI 관계도 결과 조회", description = "본인 관계도의 인물·관계·출처와 재생성 필요 여부를 조회합니다.")
    public ApiResponse<GraphResult> result(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID graphId) {
        var result = graphs.result(AiQuestionController.member(jwt), graphId);
        var summary = result.summary();
        var content = result.content();
        return ApiResponse.of(new GraphResult(summary.graphId(), summary.bookId(), summary.generatedPosition(),
                summary.wikiVersion(), summary.createdAt(), summary.currentPosition(), summary.positionMatches(),
                summary.regenerationRequired(), content.nodes(), content.edges(), content.citations()));
    }

    @GetMapping("/me/ai/graphs")
    @Operation(summary = "내 AI 관계도 목록", description = "현재 독서 진도에서 열 수 있는 본인 관계도를 조회합니다.")
    public ApiResponse<Page<AiGraphs.Summary>> list(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) UUID bookId, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        return ApiResponse.of(graphs.list(AiQuestionController.member(jwt), bookId, cursor, limit));
    }
}
