package org.example.noneplace.domain.tutorial

import org.example.noneplace.domain.auth.service.AuthTokenService
import org.example.noneplace.domain.canvas.service.CanvasMirror
import org.example.noneplace.domain.tutorial.service.TutorialService
import org.example.noneplace.domain.user.model.PlaceUser
import org.example.noneplace.domain.user.model.UserType
import org.example.noneplace.global.redis.config.TestRedisConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import kotlin.math.abs

/** 소개 페이지 체험: 16×16 그림 AI 리터치, 실제 캔버스 빈자리에 넣기 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["ai.stub-enabled=true", "auth.admin-ids=9146"],
)
@Import(TestRedisConfig::class)
@AutoConfigureWebTestClient
class TutorialApiTest {
    @Autowired lateinit var webTestClient: WebTestClient
    @Autowired lateinit var authTokenService: AuthTokenService
    @Autowired lateinit var tutorialService: TutorialService
    @Autowired lateinit var mirror: CanvasMirror

    private fun guest(): String =
        webTestClient.post().uri("/api/auth/guest").exchange().expectStatus().isOk
            .expectBody(Map::class.java).returnResult().responseBody!!["token"] as String

    private val admin get() = authTokenService.issueMember(PlaceUser("m:9146", UserType.MEMBER, "발표자", 2, 1, 1))

    /** 가운데 4×4 를 빨강(2)으로 칠한 그림 */
    private fun art(color: Int = 2) = List(256) { i -> if (i % 16 in 6..9 && i / 16 in 6..9) color else 0 }

    private fun post(path: String, token: String?, body: Any) =
        webTestClient.post().uri(path)
            .apply { if (token != null) header("Authorization", "Bearer $token") }
            .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange()

    @Suppress("UNCHECKED_CAST")
    private fun json(spec: WebTestClient.ResponseSpec) = spec.expectBody(Map::class.java).returnResult().responseBody!! as Map<String, Any>

    private fun waitMirror(x: Int, y: Int, color: Int) {
        repeat(50) {
            if ((mirror.region(x, y, 1, 1)[0].toInt() and 0xFF) == color) return
            Thread.sleep(20)
        }
    }

    @Test
    fun `게스트도 체험 상태를 볼 수 있다`() {
        webTestClient.get().uri("/api/tutorial").header("Authorization", "Bearer ${guest()}").exchange()
            .expectStatus().isOk.expectBody()
            .jsonPath("$.aiAvailable").isEqualTo(true)
            .jsonPath("$.stamped").isEqualTo(false)
            .jsonPath("$.size").isEqualTo(16)
        webTestClient.get().uri("/api/tutorial").exchange().expectStatus().isUnauthorized
    }

    @Test
    fun `AI 리터치는 다듬은 256칸을 돌려주고 실제 캔버스는 안 바뀐다, 계정당 하루 3번`() {
        val token = guest()
        val body = json(post("/api/tutorial/retouch", token, mapOf("pixels" to art(), "prompt" to "")).expectStatus().isOk)
        @Suppress("UNCHECKED_CAST") val out = body["pixels"] as List<Int>
        assertEquals(256, out.size)
        assertEquals(3, out[6 * 16 + 6]) // 가짜 AI: 칠한 칸 색 +1
        assertEquals(0, out[0]) // 흰 배경은 그대로
        assertEquals(16, body["changed"])
        repeat(2) { post("/api/tutorial/retouch", token, mapOf("pixels" to art())).expectStatus().isOk }
        post("/api/tutorial/retouch", token, mapOf("pixels" to art())).expectStatus().isEqualTo(429)
        // 관리자는 제한 없음
        repeat(4) { post("/api/tutorial/retouch", admin, mapOf("pixels" to art())).expectStatus().isOk }
    }

    @Test
    fun `그림 검증 - 256칸, 기본색만, 빈 그림 안 됨`() {
        val token = guest()
        post("/api/tutorial/retouch", token, mapOf("pixels" to List(255) { 1 })).expectStatus().isBadRequest
        post("/api/tutorial/retouch", token, mapOf("pixels" to List(256) { 256 })).expectStatus().isBadRequest
        post("/api/tutorial/retouch", token, mapOf("pixels" to List(256) { 0 })).expectStatus().isBadRequest
        post("/api/tutorial/stamp", token, mapOf("pixels" to List(256) { if (it < 3) 1 else 0 }, "name" to "임서하")).expectStatus().isBadRequest
            .expectBody().jsonPath("$.min").isEqualTo(4)
        // 이름은 필수, 1~12글자 (공백·제어 문자만이면 빈 이름)
        for (bad in listOf("", "   ", "\u0007|", "가".repeat(13)))
            post("/api/tutorial/stamp", token, mapOf("pixels" to art(), "name" to bad)).expectStatus().isBadRequest
                .expectBody().jsonPath("$.invalidName").isEqualTo(true)
        post("/api/tutorial/retouch", null, mapOf("pixels" to art())).expectStatus().isUnauthorized
    }

    @Test
    fun `작품은 빈자리에 들어가고 흰 칸은 쓰지 않는다, 계정당 1번`() {
        val token = guest()
        val res = json(post("/api/tutorial/stamp", token, mapOf("pixels" to art(5), "name" to "  임서하  ")).expectStatus().isOk)
        val x = (res["x"] as Number).toInt()
        val y = (res["y"] as Number).toInt()
        assertEquals(16, res["placed"])
        webTestClient.get().uri("/api/canvas/pixel?x=${x + 7}&y=${y + 7}").exchange().expectBody()
            .jsonPath("$.color").isEqualTo(5)
            .jsonPath("$.name").isEqualTo("임서하 (체험)")
            .jsonPath("$.member").isEqualTo(true)
        // 흰 칸(투명)은 작성자 기록도 남기지 않는다
        webTestClient.get().uri("/api/canvas/pixel?x=$x&y=$y").exchange().expectBody().jsonPath("$.name").doesNotExist()

        post("/api/tutorial/stamp", token, mapOf("pixels" to art(5), "name" to "  임서하  ")).expectStatus().isEqualTo(409)
            .expectBody().jsonPath("$.alreadyStamped").isEqualTo(true)
        webTestClient.get().uri("/api/tutorial").header("Authorization", "Bearer $token").exchange()
            .expectBody().jsonPath("$.stamped").isEqualTo(true)
    }

    @Test
    fun `최근 활동 근처와 이미 그림이 있는 곳은 후보에서 빠진다`() {
        // 관리자가 한 번 넣으면 그 주변은 최근 활동이 된다
        val first = json(post("/api/tutorial/stamp", admin, mapOf("pixels" to art(7), "name" to "발표자")).expectStatus().isOk)
        val fx = (first["x"] as Number).toInt()
        val fy = (first["y"] as Number).toInt()
        waitMirror(fx + 7, fy + 7, 7)

        val spots = tutorialService.candidates(1800)
        assertTrue(spots.isNotEmpty())
        // 작품 둘레 24칸 안쪽 자리는 없다
        assertTrue(spots.none { abs(it.x - fx) < 16 + 24 && abs(it.y - fy) < 16 + 24 }) { "too close to recent artwork" }
        // 모든 후보는 16×16 + 둘레 2칸이 전부 흰색
        val canvas = mirror.snapshot()
        for (s in spots.shuffled().take(200)) for (yy in s.y - 2 until s.y + 18) for (xx in s.x - 2 until s.x + 18)
            assertEquals(0, canvas[yy * 512 + xx].toInt(), "spot $s not empty at $xx,$yy")

        // 관리자는 여러 번 넣을 수 있고, 두 번째 작품은 첫 작품에서 떨어진 자리에 들어간다
        val second = json(post("/api/tutorial/stamp", admin, mapOf("pixels" to art(7), "name" to "발표자")).expectStatus().isOk)
        val sx = (second["x"] as Number).toInt()
        val sy = (second["y"] as Number).toInt()
        assertTrue(abs(sx - fx) >= 16 + 24 || abs(sy - fy) >= 16 + 24) { "($sx,$sy) too close to ($fx,$fy)" }
    }
}
