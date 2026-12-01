package org.example.noneplace.domain.tutorial.service

import kotlinx.coroutines.reactive.awaitSingle
import org.example.noneplace.domain.canvas.service.CanvasMirror
import org.example.noneplace.domain.canvas.service.CanvasService
import org.example.noneplace.domain.user.model.PlaceUser
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.data.redis.core.ScanOptions
import org.springframework.data.redis.core.script.RedisScript
import org.springframework.stereotype.Service

/**
 * 소개 페이지 체험: 16×16 가상 캔버스에서 만든 작품을 실제 캔버스의 빈자리에 넣는다.
 *
 * 자리 고르기 (서버가 정한다 — 화면이 좌표를 정하면 아무 데나 덮어쓸 수 있으므로)
 * - 후보: 8칸 간격 격자, 캔버스 가장자리 [EDGE] 칸 안쪽
 * - 빈자리: 작품 16×16 + 둘레 [MARGIN] 칸이 전부 흰색(0) — 남의 그림을 한 칸도 덮지 않고 붙어 보이지도 않게
 * - 최근 활동 제외: 최근 [RECENT_WINDOWS] 초 안에 바뀐 칸에서 [AVOID] 칸 이내인 자리는 뺀다(지금 누가 그리는 곳)
 * - 남은 후보 중 균등 랜덤. 30분 조건으로 없으면 10분으로 줄여 다시
 * - 쓰기는 Lua 한 번: 그 자리가 여전히 비었는지 다시 확인하고 쓴다. 그사이 누가 찍었으면 다른 후보로
 *   (방금 넣은 작품도 최근 활동이 되므로 동시에 체험하는 사람들은 서로 떨어진 자리에 들어간다)
 * - 흰색 칸은 쓰지 않는다(투명)
 */
@Service
class TutorialService(
    private val mirror: CanvasMirror,
    private val stringRedisTemplate: ReactiveStringRedisTemplate,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val stampScript: RedisScript<Long> = RedisScript.of(STAMP_LUA, Long::class.javaObjectType)

    data class Spot(val x: Int, val y: Int)
    data class Stamped(val x: Int, val y: Int, val placed: Int)

    /** 재시작 직후에도 최근 활동을 알도록 작성자 기록(시각|회원|이름)에서 최근 1시간치를 채운다 */
    @EventListener(ApplicationReadyEvent::class)
    fun seedRecentActivity() {
        val since = System.currentTimeMillis() / 1000 - RECENT_WINDOWS.max()
        stringRedisTemplate.opsForHash<String, String>()
            .scan(CanvasService.OWNER_KEY, ScanOptions.scanOptions().count(1000).build())
            .doOnNext { e ->
                val ts = e.value.substringBefore('|').toLongOrNull() ?: return@doOnNext
                val offset = e.key.toIntOrNull() ?: return@doOnNext
                if (ts >= since) mirror.seedChangedAt(offset, ts.toInt())
            }
            .count()
            .subscribe({ n -> log.info("Tutorial: scanned {} owner records for recent activity", n) }, { e -> log.warn("Tutorial seed failed: {}", e.toString()) })
    }

    /** [recentSeconds] 초 안의 활동을 피하는 빈자리 후보 전부 */
    fun candidates(recentSeconds: Int, nowSeconds: Int = (System.currentTimeMillis() / 1000).toInt()): List<Spot> {
        val pixels = mirror.snapshot()
        val changed = mirror.changedAtSnapshot()
        val since = nowSeconds - recentSeconds
        // 누적합(integral image)으로 사각형 안 개수를 O(1) 에 센다
        val n = W + 1
        val filled = IntArray(n * n)
        val recent = IntArray(n * n)
        for (y in 0 until W) {
            var rowFilled = 0
            var rowRecent = 0
            for (x in 0 until W) {
                val i = y * W + x
                if (pixels[i].toInt() != 0) rowFilled++
                if (changed[i] != 0 && changed[i] >= since) rowRecent++
                filled[(y + 1) * n + x + 1] = filled[y * n + x + 1] + rowFilled
                recent[(y + 1) * n + x + 1] = recent[y * n + x + 1] + rowRecent
            }
        }
        fun count(a: IntArray, x0: Int, y0: Int, x1: Int, y1: Int): Int {
            val l = x0.coerceIn(0, W); val t = y0.coerceIn(0, W); val r = x1.coerceIn(0, W); val b = y1.coerceIn(0, W)
            return a[b * n + r] - a[t * n + r] - a[b * n + l] + a[t * n + l]
        }
        val spots = ArrayList<Spot>()
        for (y in STEP..(W - SIZE - EDGE) step STEP) for (x in STEP..(W - SIZE - EDGE) step STEP) {
            if (count(filled, x - MARGIN, y - MARGIN, x + SIZE + MARGIN, y + SIZE + MARGIN) != 0) continue
            if (count(recent, x - AVOID, y - AVOID, x + SIZE + AVOID, y + SIZE + AVOID) != 0) continue
            spots += Spot(x, y)
        }
        return spots
    }

    /**
     * 작품을 빈자리에 넣는다. 자리가 없으면 null.
     * 작성자는 계정 이름이 아니라 체험에서 정한 [name] + " (체험)". 게스트·회원·관리자 모두 같은 모양으로 보이도록
     * 회원 표시(1)로 기록한다 (게스트 표시 👤 없이).
     */
    suspend fun stamp(user: PlaceUser, art: IntArray, name: String): Stamped? {
        require(art.size == SIZE * SIZE) { "Artwork must be ${SIZE}x$SIZE" }
        val owner = "${System.currentTimeMillis() / 1000}|1|${name.replace('|', ' ')} (체험)"
        for (window in RECENT_WINDOWS) {
            for (spot in candidates(window).shuffled().take(TRIES)) {
                val cells = buildString {
                    for (i in art.indices) if (art[i] != 0) append("%04x%04x%02x".format(spot.x + i % SIZE, spot.y + i / SIZE, art[i]))
                }
                val placed = stringRedisTemplate.execute(
                    stampScript,
                    listOf(CanvasService.CANVAS_KEY, CanvasService.OWNER_KEY),
                    listOf(
                        (spot.x - MARGIN).toString(), (spot.y - MARGIN).toString(), (SIZE + 2 * MARGIN).toString(),
                        cells, owner, CanvasService.CANVAS_CHANNEL,
                    ),
                ).awaitSingle()
                if (placed >= 0) {
                    log.info("Tutorial artwork by {} at ({},{}) cells={} window={}s", user.id, spot.x, spot.y, placed, window)
                    return Stamped(spot.x, spot.y, placed.toInt())
                }
            }
        }
        return null
    }

    companion object {
        const val SIZE = 16
        private const val W = CanvasMirror.WIDTH
        private const val STEP = 8
        private const val EDGE = 4
        private const val MARGIN = 2
        private const val AVOID = 24
        private const val TRIES = 8
        /** 먼저 30분, 자리가 없으면 10분 */
        val RECENT_WINDOWS = listOf(1800, 600)

        /**
         * KEYS = [canvasKey, ownerKey]
         * ARGV = [checkX, checkY, checkSize, cells(칸당 16진수 10글자: x 4, y 4, color 2), ownerValue, channel]
         * 확인 영역에 흰색이 아닌 칸이 하나라도 있으면 -1 (아무것도 쓰지 않음), 아니면 쓴 칸 수
         */
        private val STAMP_LUA = """
            local cx = tonumber(ARGV[1])
            local cy = tonumber(ARGV[2])
            local cs = tonumber(ARGV[3])
            for r = 0, cs - 1 do
                local off = (cy + r) * 512 + cx
                local s = redis.call('GETRANGE', KEYS[1], off, off + cs - 1)
                if string.find(s, '[^%z]') then return -1 end
            end
            local px = ARGV[4]
            local parts = {}
            for i = 1, #px, 10 do
                local x = tonumber(string.sub(px, i, i + 3), 16)
                local y = tonumber(string.sub(px, i + 4, i + 7), 16)
                local c = tonumber(string.sub(px, i + 8, i + 9), 16)
                local offset = y * 512 + x
                redis.call('SETRANGE', KEYS[1], offset, string.char(c))
                redis.call('HSET', KEYS[2], offset, ARGV[5])
                parts[#parts + 1] = struct.pack('>HHB', x, y, c)
            end
            if #parts > 0 then redis.call('PUBLISH', ARGV[6], table.concat(parts)) end
            return #parts
        """.trimIndent()
    }
}
