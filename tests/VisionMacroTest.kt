package com.santhosh.phoneagent

// JVM tests for the pure vision/macro logic (no Android runtime).
// Run: kotlinc MacroCache.kt tests/VisionMacroTest.kt -include-runtime -d /tmp/vmt.jar && java -jar /tmp/vmt.jar
fun vcheck(name: String, cond: Boolean) {
    println((if (cond) "PASS " else "FAIL ") + name)
    if (!cond) throw AssertionError(name)
}

fun main() {
    // screenHash: order-insensitive, volatile numbers ignored, content-sensitive
    val h1 = MacroCache.screenHash(listOf("Search", "ADD", "Cart", "12:30"))
    val h2 = MacroCache.screenHash(listOf("cart", "add", "search", "9"))
    vcheck("hash-order-and-volatile", h1 == h2)
    vcheck("hash-differs", h1 != MacroCache.screenHash(listOf("Search", "ADD", "Profile")))

    // learn + exact lookup; fuzzy phrasing must NOT hit (blind tap safety)
    MacroCache.clear()
    val b = MacroCache.Bounds(100, 200, 300, 280)
    vcheck("learn", MacroCache.learn("com.example", h1, "Add to Cart!", b, nowMs = 1000))
    vcheck("lookup-exact-normalised",
        MacroCache.lookup("com.example", h1, "add to cart", nowMs = 2000)?.bounds == b)
    vcheck("lookup-wrong-package",
        MacroCache.lookup("com.other", h1, "add to cart", nowMs = 2000) == null)
    vcheck("lookup-wrong-screen",
        MacroCache.lookup("com.example", "deadbeef", "add to cart", nowMs = 2000) == null)
    vcheck("lookup-fuzzy-misses",
        MacroCache.lookup("com.example", h1, "add cart", nowMs = 2000) == null)

    // sensitive labels never learned
    vcheck("learn-password-refused",
        !MacroCache.learn("com.example", h1, "Enter password", b, nowMs = 1000))
    vcheck("learn-shopping-not-pin",
        MacroCache.learn("com.example", h1, "Shopping cart", b, nowMs = 1000))
    vcheck("learn-tiny-bounds-refused",
        !MacroCache.learn("com.example", h1, "x", MacroCache.Bounds(0, 0, 4, 4), nowMs = 1000))

    // TTL expiry
    MacroCache.learn("com.example", h1, "checkout", b, nowMs = 1000)
    vcheck("ttl-expired",
        MacroCache.lookup("com.example", h1, "checkout",
            nowMs = 1000 + MacroCache.TTL_MS + 1) == null)

    // evict
    MacroCache.evict("com.example", h1, "add to cart")
    vcheck("evict", MacroCache.lookup("com.example", h1, "add to cart", nowMs = 2000) == null)

    // LRU cap
    MacroCache.clear()
    for (i in 0 until MacroCache.MAX_ENTRIES + 25) {
        MacroCache.learn("com.example", h1, "item $i", b, nowMs = 1000L + i)
    }
    vcheck("lru-cap", MacroCache.size() == MacroCache.MAX_ENTRIES)
    vcheck("lru-newest-kept",
        MacroCache.lookup("com.example", h1, "item ${MacroCache.MAX_ENTRIES + 24}",
            nowMs = 5000) != null)
    vcheck("lru-oldest-gone",
        MacroCache.lookup("com.example", h1, "item 0", nowMs = 5000) == null)

    // bounds sanity
    vcheck("bounds-sane", b.isSane(1080, 2400))
    vcheck("bounds-offscreen", !MacroCache.Bounds(2000, 200, 2200, 280).isSane(1080, 2400))
    vcheck("bounds-center", b.centerX == 200 && b.centerY == 240)

    // VLM pick parsing
    vcheck("pick-json", VisionPickParser.parse("{\"mark\": 7}", 20) == 7)
    vcheck("pick-bare", VisionPickParser.parse("7", 20) == 7)
    vcheck("pick-sentence", VisionPickParser.parse("Tap number 12 please", 20) == 12)
    vcheck("pick-none-zero", VisionPickParser.parse("{\"mark\": 0}", 20) == null)
    vcheck("pick-out-of-range", VisionPickParser.parse("{\"mark\": 99}", 20) == null)
    vcheck("pick-garbage", VisionPickParser.parse("no idea", 20) == null)
    vcheck("pick-null", VisionPickParser.parse(null, 20) == null)

    println("ALL_VISION_MACRO_TESTS_OK")
}
