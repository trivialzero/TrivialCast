package app.plainpod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Builds a transcript from lines, each lasting [secs] seconds back to back. */
private fun transcript(vararg lines: String, secs: Long = 6): List<Segment> =
    lines.mapIndexed { i, t -> Segment(i * secs * 1000, (i + 1) * secs * 1000, t) }

private val talk = listOf(
    "So the thing about the new season is that nobody expected the ending.",
    "Right, and I think the writers knew exactly what they were doing there.",
    "I went back and rewatched the first episode last night.",
    "There are clues everywhere once you start looking for them.",
    "Okay but let's talk about the soundtrack for a second.",
    "It really carried the slow scenes in the middle of the season.",
)

class AdDetectorTest {
    @Test fun findsHostReadSponsor() {
        val segs = transcript(
            *talk.take(3).toTypedArray(),
            "This episode is brought to you by Acme Socks.",
            "Acme socks are the comfiest socks I have ever worn, honestly.",
            "Go to acmesocks.com/podcast and use code SHOW for 20 percent off.",
            "And we're back. So where were we?",
            *talk.drop(3).toTypedArray(),
        )
        val ads = AdDetector.detect(segs)
        assertEquals(1, ads.size)
        assertEquals(segs[3].t0, ads[0].start) // starts on the sponsor line
        assertEquals(segs[5].t1, ads[0].end) // ends before "we're back"
    }

    @Test fun findsInsertedAdWithoutSponsorWords() {
        val segs = transcript(
            *talk.take(3).toTypedArray(),
            "Tired of paying too much for your phone bill?",
            "New customers save up to 50 dollars off their first month.",
            "Learn more at mintyphone.com. Terms and conditions apply.",
            *talk.drop(3).toTypedArray(),
        )
        val ads = AdDetector.detect(segs)
        assertEquals(1, ads.size)
        assertTrue(ads[0].start <= segs[4].t0 && ads[0].end >= segs[5].t1)
    }

    @Test fun leavesNormalTalkAlone() {
        val segs = transcript(
            *talk.toTypedArray(),
            "You can find the show notes on our website, it's all there.",
            "I read an article on theverge.com about it last week.",
            *talk.toTypedArray(),
        )
        assertEquals(emptyList<AdRange>(), AdDetector.detect(segs))
    }

    @Test fun startsAfterBreakLine() {
        val segs = transcript(
            *talk.take(2).toTypedArray(),
            "We'll be right back after this.",
            "Hey everyone, real quick.",
            "Today's sponsor is Brightbank, member FDIC.",
            "Open an account at brightbank.com, terms apply.",
            *talk.drop(2).toTypedArray(),
        )
        val ads = AdDetector.detect(segs)
        assertEquals(1, ads.size)
        assertEquals(segs[3].t0, ads[0].start)
    }

    @Test fun mergesBackToBackAds() {
        val segs = transcript(
            *talk.take(2).toTypedArray(),
            "This episode is sponsored by Acme. Visit acme.com, use code SHOW.",
            "Get free shipping on your first order.",
            "Support for this podcast comes from Zeta. Learn more at zeta.com.",
            "Sign up today for a free trial.",
            *talk.drop(2).toTypedArray(),
        )
        val ads = AdDetector.detect(segs)
        assertEquals(1, ads.size)
        assertEquals(segs[2].t0, ads[0].start)
        assertEquals(segs[5].t1, ads[0].end)
    }

    @Test fun cutsLineUpWithTranscriptLines() {
        val segs = transcript(
            *talk.toTypedArray(),
            "This show is brought to you by Acme. Go to acme.com and use code POD.",
            "That's acme.com, promo code POD.",
            *talk.toTypedArray(),
        )
        for (a in AdDetector.detect(segs)) {
            assertTrue(segs.any { it.t0 == a.start })
            assertTrue(segs.any { it.t1 == a.end })
        }
    }

    @Test fun learnedSponsorIsCaught() {
        val pitch = "Glowbrew cold coffee keeps me going through every recording session"
        val learned = Learned(ad = LearnStore.shingles(pitch).toMutableSet())
        val segs = transcript(*talk.take(3).toTypedArray(), pitch, "Seriously glowbrew cold coffee is the best", *talk.drop(3).toTypedArray())
        assertTrue(AdDetector.detect(segs).isEmpty())
        val ads = AdDetector.detect(segs, learned)
        assertEquals(1, ads.size)
        assertEquals("Learned from your edits", ads[0].reason)
    }

    @Test fun notAnAdIsRespected() {
        val line = "Go to our website and sign up, use the link, it's on the site dot com, free shipping."
        val segs = transcript(*talk.take(3).toTypedArray(), line, line, *talk.drop(3).toTypedArray())
        assertTrue(AdDetector.detect(segs).isNotEmpty())
        val learned = Learned(notAd = LearnStore.shingles(line).toMutableSet())
        assertTrue(AdDetector.detect(segs, learned).isEmpty())
    }

    /**
     * Real-world cases: each file in src/test/resources/ad-cases has lines "t0_ms|t1_ms|text",
     * and "#ad start_ms-end_ms" lines for where the ads really are. Every real ad must be at
     * least 80% covered, and nothing outside them may be cut by more than 10 seconds.
     */
    /** The shipped ad training (app/src/main/assets/ad-training.json), per show. */
    private val builtIn: Map<String, Learned> by lazy {
        val root = org.json.JSONObject(File("src/main/assets/ad-training.json").readText())
        val shows = root.getJSONArray("shows")
        (0 until shows.length()).associate { i ->
            val o = shows.getJSONObject(i)
            val l = o.getJSONObject("learned")
            fun set(k: String) = l.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.getString(it) }.toMutableSet() } ?: mutableSetOf()
            o.getString("feedUrl") to Learned(set("ad"), set("notAd"))
        }
    }

    @Test fun realWorldCases() {
        val dir = File(javaClass.classLoader!!.getResource("ad-cases")!!.toURI())
        val files = dir.listFiles { f -> f.name.endsWith(".txt") }!!.sortedBy { it.name }
        assertTrue(files.isNotEmpty())
        for (f in files) {
            val segs = mutableListOf<Segment>()
            val expected = mutableListOf<LongRange>()
            var feed = ""
            f.readLines().filter { it.isNotBlank() }.forEach { line ->
                if (line.startsWith("#feed ")) feed = line.removePrefix("#feed ").trim()
                else if (line.startsWith("#ad ")) {
                    val (a, b) = line.removePrefix("#ad ").split('-').map { it.trim().toLong() }
                    expected += a..b
                } else if (!line.startsWith("#")) {
                    val p = line.split('|', limit = 3)
                    segs += Segment(p[0].toLong(), p[1].toLong(), p[2])
                }
            }
            // Cases taken from real ad edits are checked with the app's built-in training for that show.
            val found = AdDetector.detect(segs, builtIn[feed])
            for (x in expected) {
                val covered = found.sumOf { (minOf(it.end, x.last) - maxOf(it.start, x.first)).coerceAtLeast(0) }
                assertTrue("${f.name}: ad ${x.first}-${x.last} only ${covered * 100 / (x.last - x.first)}% cut",
                    covered >= (x.last - x.first) * 8 / 10)
            }
            // Over-cutting counts only transcript lines that are the show (cases made from edits have gaps).
            val show = segs.filter { sg -> expected.none { sg.t0 < it.last && sg.t1 > it.first } }
            for (a in found) {
                val intoShow = show.sumOf { (minOf(a.end, it.t1) - maxOf(a.start, it.t0)).coerceAtLeast(0) }
                assertTrue("${f.name}: cut ${a.start}-${a.end} goes ${intoShow / 1000}s into the show", intoShow <= 10_000)
            }
        }
    }
}

class AdEditsTest {
    private val ad = AdRange(10_000, 40_000, "Sponsor read")

    @Test fun extendsByMarkingNeighbouringLines() {
        assertEquals(listOf(AdRange(5_000, 40_000, "Edited by you")), AdEdits.apply(listOf(ad), 5_000, 12_000, isAd = true))
    }

    @Test fun shrinksByUnmarking() {
        assertEquals(listOf(AdRange(10_000, 30_000, "Edited by you")), AdEdits.apply(listOf(ad), 30_000, 45_000, isAd = false))
    }

    @Test fun splitsByUnmarkingTheMiddle() {
        val r = AdEdits.apply(listOf(ad), 20_000, 25_000, isAd = false)
        assertEquals(listOf(10_000L to 20_000L, 25_000L to 40_000L), r.map { it.start to it.end })
    }

    @Test fun addsNewCut() {
        val r = AdEdits.apply(listOf(ad), 100_000, 130_000, isAd = true)
        assertEquals(2, r.size)
        assertEquals("Marked by you", r[1].reason)
    }

    @Test fun removesWholeCut() {
        assertTrue(AdEdits.apply(listOf(ad), 10_000, 40_000, isAd = false).isEmpty())
    }
}
