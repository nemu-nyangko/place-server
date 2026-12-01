package org.example.noneplace.domain.tutorial.present

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.example.noneplace.domain.canvas.service.AIRetouchService
import org.example.noneplace.domain.tutorial.service.TutorialService
import org.example.noneplace.domain.tutorial.service.TutorialService.Companion.SIZE
import org.example.noneplace.domain.user.service.UserService
import org.example.noneplace.global.ratelimit.RateLimitService
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

data class ArtworkRequest(val pixels: List<Int> = emptyList(), val prompt: String = "")
data class StampRequest(val pixels: List<Int> = emptyList(), val name: String = "")

/**
 * 소개 페이지 체험 API. 16×16 그림은 색 번호 0~255, 행 우선 256칸.
 *
 * 부스에서 관리자 기기로만 진행하므로 관리자만 쓸 수 있다(게스트·일반 회원은 403).
 * 아무나 쓰면 캔버스에 16×16 작품을 끝없이 넣을 수 있기 때문.
 * AI 비용을 지키려고 리터치는 서버 전체 분당 상한만 둔다.
 */
@Tag(name = "Tutorial", description = "소개 페이지 체험: 16×16 그림 AI 리터치, 실제 캔버스에 넣기")
@RestController
@RequestMapping("/api/tutorial")
class TutorialController(
    private val userService: UserService,
    private val tutorialService: TutorialService,
    /** 실제 AI 가 없으면 null → 리터치 503 (화면은 내 그림 그대로 진행) */
    private val aiRetouchService: AIRetouchService?,
    private val rateLimitService: RateLimitService,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Operation(summary = "체험 상태", description = "AI 리터치 가능 여부 (관리자만)")
    @GetMapping
    suspend fun status(@RequestHeader("Authorization", required = false) authorization: String?): ResponseEntity<Map<String, Any>> {
        adminOrError(authorization)?.let { return it }
        return ResponseEntity.ok(mapOf("aiAvailable" to (aiRetouchService != null), "size" to SIZE))
    }

    @Operation(summary = "체험 AI 리터치", description = "16×16 그림을 AI 로 다듬어 다듬은 256칸을 돌려줍니다. 실제 캔버스는 바뀌지 않습니다.")
    @PostMapping("/retouch")
    suspend fun retouch(
        @RequestBody request: ArtworkRequest,
        @RequestHeader("Authorization", required = false) authorization: String?,
    ): ResponseEntity<Map<String, Any>> {
        adminOrError(authorization)?.let { return it }
        val art = validate(request.pixels) ?: return error(HttpStatus.BAD_REQUEST, "Invalid artwork")
        if (art.none { it != 0 }) return error(HttpStatus.BAD_REQUEST, "Empty artwork")
        if (request.prompt.length > MAX_PROMPT) return error(HttpStatus.BAD_REQUEST, "Prompt too long")
        val ai = aiRetouchService ?: return error(HttpStatus.SERVICE_UNAVAILABLE, "AI retouch unavailable", "aiUnavailable" to true)
        if (!rateLimitService.tryAcquire("tut-ai-all", AI_ALL_PER_MINUTE, 60))
            return error(HttpStatus.TOO_MANY_REQUESTS, "Too many retouches", "limited" to true)
        val result = try {
            ai.retouchArtwork(art, SIZE, request.prompt.trim())
        } catch (e: Exception) {
            log.warn("Tutorial AI retouch failed: {}", e.toString())
            return error(HttpStatus.BAD_GATEWAY, "AI retouch failed", "aiFailed" to true)
        }
        if (result.refused) return error(HttpStatus.UNPROCESSABLE_ENTITY, "Refused", "refused" to true, "message" to result.message)
        val out = art.copyOf()
        for (e in result.edits) if (e.x in 0 until SIZE && e.y in 0 until SIZE && e.color in 0 until 256) out[e.y * SIZE + e.x] = e.color
        return ResponseEntity.ok(
            mapOf("pixels" to out.toList(), "changed" to out.indices.count { out[it] != art[it] }, "message" to result.message)
        )
    }

    @Operation(summary = "작품 넣기", description = "16×16 작품을 실제 캔버스의 빈자리(최근 활동이 없는 곳) 중 무작위 한 곳에 넣습니다. 작성자는 직접 정한 이름 + ' (체험)'. 관리자만.")
    @PostMapping("/stamp")
    suspend fun stamp(
        @RequestBody request: StampRequest,
        @RequestHeader("Authorization", required = false) authorization: String?,
    ): ResponseEntity<Map<String, Any>> {
        adminOrError(authorization)?.let { return it }
        val art = validate(request.pixels) ?: return error(HttpStatus.BAD_REQUEST, "Invalid artwork")
        if (art.count { it != 0 } < MIN_CELLS) return error(HttpStatus.BAD_REQUEST, "Too few pixels", "min" to MIN_CELLS)
        val name = cleanName(request.name) ?: return error(HttpStatus.BAD_REQUEST, "Invalid name", "invalidName" to true, "maxName" to MAX_NAME)

        val stamped = tutorialService.stamp(art, name)
            ?: return error(HttpStatus.SERVICE_UNAVAILABLE, "No empty spot", "noSpace" to true)
        return ResponseEntity.ok(mapOf("x" to stamped.x, "y" to stamped.y, "size" to SIZE, "placed" to stamped.placed))
    }

    /** 정확히 256칸, 색 번호 0~255 (실제 캔버스와 같은 팔레트: 기본 16색 + 컬러피커) */
    private fun validate(pixels: List<Int>): IntArray? =
        if (pixels.size == SIZE * SIZE && pixels.all { it in 0 until 256 }) pixels.toIntArray() else null

    /** 제어 문자·구분자(|) 제거, 공백 정리. 1~[MAX_NAME] 글자가 아니면 null */
    private fun cleanName(raw: String): String? {
        val name = raw.filter { !it.isISOControl() && it != '|' }.trim().replace(Regex("\\s+"), " ")
        val length = name.codePointCount(0, name.length)
        return if (length in 1..MAX_NAME) name else null
    }

    /** 로그인 안 했으면 401, 관리자가 아니면 403, 관리자면 null */
    private suspend fun adminOrError(authorization: String?): ResponseEntity<Map<String, Any>>? {
        val user = userService.resolve(authorization) ?: return error(HttpStatus.UNAUTHORIZED, "Unauthorized")
        return if (user.isAdmin) null else error(HttpStatus.FORBIDDEN, "Admin only", "adminOnly" to true)
    }

    private fun error(status: HttpStatus, message: String, vararg extra: Pair<String, Any>): ResponseEntity<Map<String, Any>> =
        ResponseEntity.status(status).body(mapOf("error" to message) + extra)

    companion object {
        private const val MAX_PROMPT = 300
        private const val MIN_CELLS = 4
        const val MAX_NAME = 12
        private const val AI_ALL_PER_MINUTE = 30L
    }
}
