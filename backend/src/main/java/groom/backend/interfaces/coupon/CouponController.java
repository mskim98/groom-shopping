package groom.backend.interfaces.coupon;

import groom.backend.application.coupon.CouponAsyncIssueService;
import groom.backend.application.coupon.CouponIssueService;
import groom.backend.application.coupon.CouponIssueStatus;
import groom.backend.application.coupon.strategy.CouponIssueResult;
import groom.backend.application.coupon.strategy.CouponIssueStrategy;
import groom.backend.application.coupon.strategy.CouponIssueStrategySelector;
import groom.backend.application.coupon.strategy.KafkaIssueStrategy;
import groom.backend.common.annotation.CheckPermission;
import groom.backend.common.exception.BusinessException;
import groom.backend.common.exception.ErrorCode;
import groom.backend.domain.coupon.service.CouponCommonService;
import groom.backend.domain.auth.entity.User;
import groom.backend.interfaces.coupon.dto.request.CouponCreateRequest;
import groom.backend.interfaces.coupon.dto.request.CouponSearchCondition;
import groom.backend.interfaces.coupon.dto.request.CouponUpdateRequest;
import groom.backend.interfaces.coupon.dto.response.CouponIssueResponse;
import groom.backend.interfaces.coupon.dto.response.CouponResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

// @Tag : Swagger 문서에서 이 컨트롤러의 API들을 'Coupon' 그룹으로 묶어 보여준다.
@Tag(name = "Coupon", description = "쿠폰 발급 및 사용, 조회 API")
// @Validated : 파라미터(@PathVariable, @RequestParam 등)의 검증 어노테이션을 동작하게 한다.
@Validated
// @Slf4j : Lombok이 'log' 라는 Logger 객체를 자동 생성해줘 직접 선언할 필요가 없다.
@Slf4j
// @RestController : @Controller + @ResponseBody. 반환값을 자동으로 JSON 본문으로 변환한다.
@RestController
// @RequiredArgsConstructor : final 필드만 받는 생성자를 Lombok이 만들어, 스프링이 생성자 주입을 하게 한다.
@RequiredArgsConstructor
// @RequestMapping : 이 컨트롤러의 모든 URL 앞에 공통으로 붙는 기본 경로.
@RequestMapping("/v1/coupon")
// @CheckPermission : 커스텀 권한 검사 어노테이션(AOP). USER 또는 ADMIN 권한이 있어야 접근 가능.
@CheckPermission(roles = {"USER", "ADMIN"}, mode = CheckPermission.Mode.ANY, page = CheckPermission.Page.FO)
public class CouponController {
  // private final : 값이 한 번 주입되면 바뀌지 않도록 막고(final),
  // 의존성 주입 제어를 스프링에 넘기며, 외부에서 접근/교체할 수 없게 해(private) 안전하게 사용한다.
  private final CouponCommonService couponCommonService;
  private final CouponIssueService couponIssueService;
  private final CouponAsyncIssueService couponAsyncIssueService;
  private final CouponIssueStrategySelector issueStrategySelector;

  @GetMapping("/{coupon_id}")
  @Operation(summary = "단일 쿠폰 조회", description = "지정된 id의 쿠폰을 조회합니다.")
  @ApiResponses(value = {
          @ApiResponse(responseCode = "200", description = "Created",
                  content = {@Content(schema = @Schema(implementation = CouponResponse.class))}),
          @ApiResponse(responseCode = "404", description = "Not Found")
  })
  public ResponseEntity<CouponResponse> findCoupon(
          @PathVariable("coupon_id")
          @Schema(description = "Path Value", example = "1")
          Long couponId) {
    CouponResponse response = couponCommonService.findCoupon(couponId);
    if (response == null) {
      return ResponseEntity.notFound().build();
    }
    return ResponseEntity.ok(response);
  }

  @GetMapping
  @Operation(
          summary = "쿠폰 조건부 검색 (페이징)",
          description = "쿠폰 이름, 타입, 활성 상태 등의 조건을 이용해 쿠폰을 검색합니다."
  )
  @ApiResponses({
          @ApiResponse(responseCode = "200", description = "검색 성공",
                  content = @Content(schema = @Schema(implementation = CouponResponse.class))
          ),
//          @ApiResponse(responseCode = "400", description = "잘못된 요청 파라미터",
//                  content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
  })
  public ResponseEntity<Page<CouponResponse>> searchCoupon(
          @Parameter(description = "검색 조건", required = false)
          @ModelAttribute CouponSearchCondition condition,
          @Parameter(description = "페이징 정보", required = false)
          @PageableDefault(size = 10) Pageable pageable) {
    Page<CouponResponse> response = couponCommonService.searchCoupon(condition, pageable);
    return ResponseEntity.ok(response);
  }

  // 측정 대상 발급 경로는 이것 하나다
  // 어느 방식으로 처리할지는 설정(coupon.issue.strategy)이 정하고 이 메서드는 결과만 응답으로 옮긴다
  // 라운드마다 다른 URL 을 때리면 경로 길이 · 인증 · 직렬화 비용이 함께 달라져 비교가 성립하지 않는다
  @Operation(
          summary = "쿠폰 발급",
          description = """
          설정된 발급 전략으로 처리합니다.
          kafka(기본) · stream 전략은 Redis 선점 뒤 확정 신호를 기다려 200 을 반환합니다. 기다림이 실패하면 요청 스레드가 직접 발급하고,
          그 DB 저장까지 실패하면 503 입니다. 요청 스레드가 중단돼 확정을 못 기다린 경우만 202 + requestId 이고,
          그때는 상태 조회 API 로 확정 결과를 확인합니다.
          """
  )
  @ApiResponses({
          @ApiResponse(responseCode = "200", description = "발급 확정"),
          @ApiResponse(responseCode = "202", description = "요청 접수(확정 대기 중 요청 스레드가 중단된 경우)"),
          @ApiResponse(responseCode = "409", description = "품절(COUPON_OUT_OF_STOCK) · 중복(COUPON_ALREADY_ISSUED) · 경합(COUPON_ISSUE_CONTENTION)"),
          @ApiResponse(responseCode = "503", description = "판정 불가 또는 대기 실패 뒤 DB 저장 실패(COUPON_ISSUE_UNAVAILABLE)"),
          @ApiResponse(responseCode = "404", description = "존재하지 않는 쿠폰")
  })
  @PostMapping("/issue/{coupon_id}")
  public ResponseEntity<Map<String, String>> issueCoupon(
          @Parameter(description = "JWT 인증 후 주입된 사용자 정보")
          @AuthenticationPrincipal(expression = "user") User user,
          @Parameter(description = "쿠폰 ID", example = "1")
          @PathVariable("coupon_id") Long couponId) {
    CouponIssueResult result = issueStrategySelector.current().issue(couponId, user);
    return switch (result.status()) {
      case SUCCESS -> ResponseEntity.ok(Map.of(
              "couponIssueId", String.valueOf(result.couponIssueId()),
              "status", CouponIssueStatus.SUCCESS));
      // 202 는 "받았고 처리 중"이다. 대기 순번은 응답하지 않는다 -
      // 발급 판정은 컨슈머 도달 순서로 정해지므로 적재 순번을 돌려주면 지킬 수 없는 순서를 약속하게 된다
      case ACCEPTED -> ResponseEntity.accepted().body(Map.of(
              "requestId", result.requestId(),
              "status", CouponIssueStatus.WAITING));
      // 실패는 예외로 던져 ErrorResponse 의 code 필드에 사유 이름이 실리게 한다
      // 부하 스크립트가 그 이름으로 품절 · 중복 · 경합을 나누고, 그 분리가 라운드 비교의 근거다
      case SOLD_OUT -> throw new BusinessException(ErrorCode.COUPON_OUT_OF_STOCK);
      case ALREADY_ISSUED -> throw new BusinessException(ErrorCode.COUPON_ALREADY_ISSUED);
      case CONTENTION -> throw new BusinessException(ErrorCode.COUPON_ISSUE_CONTENTION);
      // 판정 자체가 불가능한 상태다. 409 로 묶으면 "거절됐다" 와 구별되지 않아
      // 클라이언트가 재시도해야 하는지 아닌지를 응답만 보고 정할 수 없다
      case UNAVAILABLE -> throw new BusinessException(ErrorCode.COUPON_ISSUE_UNAVAILABLE);
    };
  }



  @Operation(
          summary = "쿠폰 비동기 발급 (대규모 트래픽용)",
          description = """
          접수 단계의 Redis 게이트를 통과한 요청만 적재(kafka 전략은 요청 토픽, 그 밖은 Redis 요청 스트림)하고 requestId 를 반환합니다(202 Accepted).
          품절·중복이 확정된 요청은 싣지 않고 즉시 409 로 거절합니다.
          저장은 컨슈머가 쿠폰 행 잠금 아래 배치로 하고, 처리 결과는 상태 조회 API 로 polling 합니다.
          Redis 가 끊기면 DB 행 잠금 경로가 그 자리에서 발급하고 200 을 반환합니다.
          """
  )
  @ApiResponses({
          @ApiResponse(responseCode = "202", description = "요청 접수(처리 대기)"),
          @ApiResponse(responseCode = "200", description = "Redis 장애로 DB 경로가 발급 확정"),
          @ApiResponse(responseCode = "409", description = "접수 게이트 거절 - 품절(COUPON_OUT_OF_STOCK) 또는 중복(COUPON_ALREADY_ISSUED)"),
          @ApiResponse(responseCode = "503", description = "재고 키 미초기화 - 판정 불가, 또는 요청 발행 실패(COUPON_ISSUE_UNAVAILABLE)"),
          @ApiResponse(responseCode = "404", description = "존재하지 않는 쿠폰")
  })
  @PostMapping("/issue-async/{coupon_id}")
  public ResponseEntity<Map<String, String>> issueCouponAsync(
          @Parameter(description = "JWT 인증 후 주입된 사용자 정보")
          @AuthenticationPrincipal(expression = "user") User user,
          @Parameter(description = "쿠폰 ID", example = "1")
          @PathVariable("coupon_id") Long couponId) {
    // 고른 전략의 컨슈머만 뜨므로 접수도 같은 곳에 실어야 확정된다
    CouponIssueStrategy strategy = issueStrategySelector.current();
    CouponIssueResult result = strategy instanceof KafkaIssueStrategy kafka
            ? kafka.accept(couponId, user.getId())
            : couponAsyncIssueService.enqueue(couponId, user.getId());
    // 202 Accepted: "요청은 받았고 처리는 비동기로 진행 중". 대기 순번은 응답하지 않는다 -
    // 발급 판정은 컨슈머 도달 순서로 정해지므로, 큐에 적재된 순번을 돌려주면 지킬 수 없는 순서를 약속하게 된다.
    return switch (result.status()) {
      case ACCEPTED -> ResponseEntity.accepted().body(Map.of(
              "requestId", result.requestId(),
              "status", CouponIssueStatus.WAITING));
      // Redis 장애로 DB 경로가 그 자리에서 발급한 경우다. 확정까지 끝났으므로 202 가 아니라 200 이다
      case SUCCESS -> ResponseEntity.ok(Map.of(
              "couponIssueId", String.valueOf(result.couponIssueId()),
              "status", CouponIssueStatus.SUCCESS));
      case SOLD_OUT -> throw new BusinessException(ErrorCode.COUPON_OUT_OF_STOCK);
      case ALREADY_ISSUED -> throw new BusinessException(ErrorCode.COUPON_ALREADY_ISSUED);
      case UNAVAILABLE -> throw new BusinessException(ErrorCode.COUPON_ISSUE_UNAVAILABLE);
      // 접수 경로가 CONTENTION 을 내는 자리는 없다
      default -> throw new BusinessException(ErrorCode.SERVER_ERROR);
    };
  }

  @Operation(
          summary = "쿠폰 비동기 발급 상태 조회",
          description = "requestId 로 발급 처리 상태(WAITING/SUCCESS/FAILED:사유/UNKNOWN)를 조회합니다."
  )
  @GetMapping("/issue-async/{request_id}/status")
  public ResponseEntity<Map<String, String>> getIssueStatus(
          @Parameter(description = "발급 요청 ID")
          @PathVariable("request_id") String requestId) {
    String status = couponAsyncIssueService.getStatus(requestId);
    return ResponseEntity.ok(Map.of("requestId", requestId, "status", status));
  }

  @Operation(
          summary = "내 쿠폰 조회",
          description = "로그인한 사용자의 미사용 쿠폰 목록을 조회합니다."
  )
  @ApiResponses({
          @ApiResponse(responseCode = "200", description = "조회 성공",
                  content = @Content(schema = @Schema(implementation = CouponIssueResponse.class))),
          @ApiResponse(responseCode = "401", description = "인증 실패",
                  content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
  })
  @GetMapping("/me")
  public ResponseEntity<List<CouponIssueResponse>> myCoupon(
          @Parameter(description = "JWT 인증 후 주입된 사용자 정보")
          @AuthenticationPrincipal(expression = "user") User user) {
    // 사용자 정보 추출
    // 토큰 유효성 검사는 security 측에서 한다.
    log.info("user identified : {}", user.getName());

    Long userId = user.getId();

    // 내 미사용 쿠폰 조회
    List<CouponIssueResponse> response = couponIssueService.searchMyCoupon(userId);

    return ResponseEntity.ok(response);
  }

}
