# Working on old-books-bank

This repo turns OCR'd facsimile scans into EPUB and PDF. Read `README.md` first
for what the tasks do; this file is about how to work on them.

## The one structural idea

Acquisition and interpretation are separate, and must stay that way.

`bb/litteraturbanken.clj` talks to a live browser and is slow, non-reproducible,
and hard to test. `bb/book.clj` is pure functions over a banked EDN file, and is
fast, deterministic, and where nearly all the interesting logic lives.

So: **never fix a text problem by re-downloading.** The EDN in `data/` holds each
line's geometry precisely so that paragraph detection, chapter headings and
hyphenation can be re-derived offline. If the output is wrong, the fix belongs
in `book.clj`, and you can verify it in seconds against a banked book.

The exception is a *banking* fault. Pages that came back stale, duplicated or
empty hold no geometry to re-derive, so only a fresh download repairs them. The
distinct-page count every download prints is how to tell the two kinds of problem
apart before choosing where to look — see **The pager is not evidence**.

The contract between the two stages:

```clojure
{:book  {:title :author :contributors :url :author-id :title-id :page-count :range :downloaded}
 :pages [{:page 1 :lines [{:top 120.0 :frags [["Konun" 96.0 22.4 9.0]    ; text left width size
                                              ["gen"  118.8 12.1 9.0]]}]}]}
```

Any acquisition namespace that emits this renders for free.

### Lines are fragments, not words

The OCR layer wraps *fragments*: `Konungen` can arrive as three spans, each
ending in a nbsp, separated by whitespace in the markup. Reading a line's
`textContent` therefore invents a space at every break — which is how an early
version of this project produced text like `K onun gen`.

The fix is geometric, and it is why fragments are banked rather than text.
`join-frags` takes a width in pixels and calls every wider gap a space;
`space-threshold` and `page-threshold` are where that width is decided.

`read-book` hydrates each line through this, adding `:text`, `:left`, `:right`
and `:size`, so everything downstream sees the shape it always did.

### A word space is a per-line width, not a per-book constant

This project ran first on one constant across all books, then on one per book,
chosen from how often its gaps came back too narrow to be spaces. Both are
wrong for the same reason: the type is justified. The compositor stretches and
shrinks the word spaces on every line to reach the right margin, while the gaps
*inside* a word the OCR split stay narrow whatever the line does.

Measured on dagbok 3, the word-space width runs from 0.38 to 1.13 of the type
size between the 1st and 99th percentile of lines, and the split width sits at
0.09 to 0.15. Any single threshold has to clear the widest split and duck under
the narrowest space; over a volume those bands overlap, and within one line they
almost never do.

A second thing was making it worse. Normalizing a gap by the `size` the OCR
reports for the fragment to its left destroys the separation it was meant to
create: `size` is an integer that swings by half again within one printed line —
one line reports 4, 5, 6 and 7 for the same type — so in raw pixels a line reads
`2.7 6.4 2.1 1.9 5.2 1.5 1.3 5.3`, cleanly bimodal, and normalized it reads
`0.68 0.91 0.42 0.27 0.74 0.11 0.13 0.55`, not bimodal at all. A printed line is
one type size by definition, so a per-line reading needs no normalizing.

So `space-threshold` sorts a line's pixel gaps, takes the widest ratio step
between neighbours, and splits there when the step is at least `:min-step` and
the narrow side is under `:split-ceiling` of the page's median type size.
`page-scale` is the only place `size` is still read, and only as a page median,
where the noise averages out.

There is no knob left. Nothing is recorded per book and nothing is passed in.

### A line that cannot tell asks its page

A line finds that step only when it holds both populations, and plenty do not:
one that is all whole words shows a single band, and so does one that is all
broken word. Reading those as "every gap is a space" is right for a volume whose
OCR keeps words whole and ruinous for one whose OCR does not.

| volume | gaps under 2px | lines that find a step |
|---|---|---|
| *Fersenska mordet* | 50.3% | 76% |
| dagbok 3 | 37.2% | 62% |
| the other eight | 0.3–1.7% | 1–5% |

Fersenska splits words so relentlessly that most of its lines can see it, and the
eight clean volumes split so little that almost none can and none needs to. Only
dagbok 3 lives in between, and its 38% of undecided lines threw out 3,186 badly
shattered ones, which is what the volume looked like in the reader. Its own page
31 is the shape of it: gaps of 0.9–1.5px against 3.3–7.2px, textbook bimodal,
rejected because the step came to 2.20 against a `:min-step` of 2.25, while every
neighbouring line on the page resolved at 2.16–2.92.

So `page-threshold` asks the page. Lines that found a step lend it to lines that
did not, and a page where too few found one — a clean page, by that same measure
— lends nothing and leaves every gap a space. It lends low in its thresholds
rather than the middle, because the cost is lopsided: too high swallows the
narrow space after a word ending in `f`, whose ink overhangs its box, and
forfeits two whole words (`af hvad` came back as `afhvad`), while too low merely
leaves one word split.

A count of lines is not enough to decide a page has spoken, and this is the trap
to know about. Three lines of one 43-line page of dagbok 5 are a cast list set
with dot leaders; the runs of dots read as split words and yielded a threshold
of 2.9px, which lent to the body paragraphs above swallowed their narrower word
spaces and ran `att bevilja densamma` together. Requiring a *share* of the page
— `:min-page-share`, against a median share of 0.00 on the seven cleanest
volumes and 0.69 and 0.93 on the two that split — costs dagbok 3 0.3 points and
removes every case of that kind.

The line still decides wherever it can, and the page is consulted only in its
silence, so the eight clean volumes are all but untouched: 69 lines between
them, none of them body prose, mostly runs of index dashes and the same dot
leaders.

### Measure spacing against the shelf, not against token shapes

The obvious proxies are worse than no measurement. Counting tokens of 14+
characters as words glued together and single characters as words shattered
mostly counts Swedish: `i` is a preposition that occurs 2884 times in dagbok 3
alone, and `riddarhussekreterarens` is one word.

`bb spacing-report` asks the shelf instead. A word is known if it appears, whole,
three times or more among the *other* volumes' raw fragments; a rendering scores
the share of its letters landing in known words. Letters, so that gluing and
shattering both cost something. Raw fragments, so the yardstick does not move
with the rule under test. Leave-one-out, so a volume cannot vouch for itself.

And a known word must be **four letters or more**, which is the whole difference
between a measurement and a mirror. Every letter of the alphabet occurs often
enough across the shelf to be a word in its own right, and so do `en`, `är`,
`an`, `ta`, `la` and `ed`. Score every known word and a line shattered into
letters and pairs comes back near 100%: the metric goes blind to the one failure
it exists to catch. That is not hypothetical — the per-line rule shipped reading
dagbok 3 *worse* than the constant it replaced, and this report called it an
improvement. Short words are dropped from the numerator but kept in the total, so
breaking a word up can never pay; genuine short words earn nothing either, which
costs every rendering the same.

Sanity-check the metric before trusting it, on a sentence whose right answer is
known: read correctly 80%, shattered 23%, run together 0%. A proxy that cannot
rank those three is measuring Swedish.

Scores run low by construction, so read them against each other and against the
same volumes yesterday, never against 100:

| volume | per-book constant | per line | per line, page asked |
|---|---|---|---|
| dagbok 3 | 66.1% | 65.4% | **69.8%** |
| *Fersenska mordet* | 70.1% | 71.5% | **71.9%** |
| the other eight | 69.1–73.5% | 69.1–73.5% | 69.1–73.5% |

Count shattered lines alongside the score, since that is the failure the score
is weakest at seeing even after the fix: over the same three columns, 353 →
3,186 → 724 for dagbok 3, and 3 → 29 → 4 for *Fersenska mordet*. The rest sit
between 1 and 41 throughout.

A change that lowers any volume's share is wrong however well the page you were
looking at reads.

### Printed lines are not overlay divs

The overlay sometimes breaks one printed line into several divs that share a
baseline, and their document order is not reading order: on page 10 of *Fersenska
mordet* the tops run 507, 513, 531, 544 and then back to 531, 507.

Read naively, a handful of misread words becomes a cascade of one-word
paragraphs and the middle of the page comes out scrambled — damage that reads as
far worse than the 3% of words actually misread. `merge-line-segments` groups
divs by baseline and reads the segments left to right. The 2px tolerance is safe
because segments agree to a fraction of a pixel while the closest distinct lines
sit 5px apart.

It is rare and clustered: 4 pages of 52 in *Fersenska mordet*, 8 of 517 in dagbok
1, and byte-identical output everywhere else. That comparison is the test to
re-run if you touch the merge — a change that alters an unaffected page is wrong.

### Type size is noisy; footnotes need two signals

Footnotes are set at the foot of the page in smaller, tighter-set type, and
`split-notes` lifts them out into pandoc inline footnotes so they stop landing
in the middle of whatever sentence the page break fell on.

Getting there cost two wrong guesses, both worth not repeating:

- **`:size` is unreliable per line.** Isolated body lines come back a point or
  two small, at the body's own left and right margins. In one volume 92 pages
  had exactly one "small" line — all noise. So a run of at least two is
  required, confirmed by leading tighter than the body's.
- **The gap above a note block is not a signal.** It looks like the obvious one,
  but measured against body leading it ranges from 0.7 to 1.6: a note often sits
  *closer* to the last body line than body lines sit to each other.

The lesson generalises. When a signal looks obvious, measure its distribution
across a whole volume before building on it. Both mistakes would have passed a
spot check on a single page.

## The fast loop

Load `bb/book.clj` into a bb REPL and run the pure functions against a real
book. This is the whole development cycle for rendering work:

```clojure
(def pages (:pages (book/read-book "data/hedvig-elisabet-charlotta-dagbok1.edn")))
(book/running-head-patterns pages)
(->> pages (drop 40) (take 2) book/book->blocks (map book/block->markdown))
```

Check a heuristic against the pages it should catch *and* the pages it should
not. The scans corrupt every signal somewhere, so a rule that reads beautifully
usually has counter-examples a few pages away — `chapter-numeral` exists because
roman numerals come back as things like `vm .` and `Lxxm .`.

Acquisition has a cheap loop of its own: bank a slice somewhere harmless and read
the summary.

```bash
bb download-book --start 255 --end 265 --out /tmp/probe.edn
```

The line it ends with — pages, with text, distinct — is the regression test for
anything touching page navigation, and it leaves `data/` alone.

## Reaching the browser

Only needed when working on acquisition.

```
bb task --(nrepl client)--> relay :3339 --(websocket :3340)--> Epupp
--> Scittle REPL in the reader tab
```

Connection order: see `README.md` **Quick start**. Use Epupp **Relay** + Calva
Epupp→3339, not Direct/scittle (Direct is Calva hosting the WebSocket; bb's TCP
client cannot talk to it).

Calva's **epupp** session and bb's `browser-eval` (via `babashka.nrepl-client`
→ relay `:3339`) both reach the same tab. They work fine sequentially — do
**not** overlap evals. `sci.nrepl` routes browser replies through a single
`!last-ctx`, so concurrent clients steal each other's responses and hang the
waiting client (and a hung bb eval blocks that nREPL session until jack-in
restart).

`(litteraturbanken/browser-eval 3339 '(some form))` evaluates in the page.

Browser code is written as **quoted Clojure forms**, serialized with `pr-str` at
the edge inside `browser-eval`. Keep it that way — it reads and edits as code
rather than as a string.

### What runs over there

[Scittle](https://github.com/babashka/scittle) (SCI in the browser), not
ClojureScript and not Node. Direct DOM access via `js/` interop, most of
`clojure.core`, real keywords, `^:async` functions with `await`. No npm, no
requiring your own namespaces. Return data as the eval result rather than
printing it — `prn` output is not reliably captured.

### Navigation hangs the REPL

The reader is an AngularJS SPA, so page changes are client-side and the REPL
survives them — that is what makes page-by-page downloading possible. But a
*full* page load tears down the REPL, and the eval never returns; the connection
hangs until a human cancels it. If you ever set `js/window.location`, defer it:

```clojure
(js/setTimeout #(set! (.-location js/window) url) 50)
```

Prefer inspecting the live page over guessing at its structure. The reader's DOM
is the source of truth about what a selector will match.

### The pager is not evidence

The reader answers *which page are you showing?* two ways, and only one is true.
The pager in `.pages` is derived from the Angular location we set ourselves, so it
reads as the target the moment we ask: measured across twelve pages it matched at
poll 0, while the facsimile image caught up at poll 1. And the reader drops a page
change now and then — from the REPL exactly as from a mouse, where a human
clicking *next* sometimes needs several goes. The pager still says yes.

Trust the image instead. `img.faksimil`'s src ends `..._0260.jpeg`, and that
number is the page on screen. `fresh?` requires it, plus a text layer that has
stopped changing and is not still the text just banked, and `fetch-page!` re-sends
the navigation every 20 polls to unstick a dropped change.

This matters because a stale read is silent. Believing the pager, an earlier
version banked whatever happened to be on screen: dagbok 1 came back as 506 pages
of text carrying 113 distinct pages, in runs of up to 13, and its PDF read as a
book until someone counted. Every download therefore ends with pages-with-text
against distinct pages. If those differ, the reader was serving pages it had
already served.

Fingerprint the whole text layer, never its opening. While `:fp` was the first 60
characters, two pages that began alike — a diary repeating its running header and
date — could never satisfy *differs from the page before*, so they were polled to
exhaustion and banked empty; pages 260 and 261 of dagbok 5 did exactly that,
twice, before `:fp` became a hash of the full text. Pages that genuinely never
render are banked empty and reported as stale, which is the honest outcome: a
visible gap beats an invisible duplicate.

### An unanswered eval is worse than a failed one

While the page-side REPL is absent — mid page load, or before Epupp reconnects —
an eval is not refused. Nobody answers it, and nothing times out. Two ways that
bites:

- The asking thread waits forever. Every browser call made while a reload is in
  flight needs its own deadline; `try-eval` is that, on a daemon thread so a lost
  question dies with the process.
- A single lost eval parks the whole nREPL *session*, because a session runs
  evaluations one at a time. Your next eval then looks hung too, and the
  misleading conclusion is that the relay or the site broke. Check with a fresh
  process (`bb -e ...`) before believing that; the relay is usually fine.

So: never poll the browser from the long-lived editor REPL session. Polling
belongs in a task process, where a stuck thread costs nothing and exits with the
run. `bank-series` is the worked example — it crosses volumes, which *is* a full
page load, and waits out the reconnect with `await-reader`.

### The catalog is plain HTTP

Not everything about a book needs the reader. `list-titles` uses the site's own
JSON API, the one the SPA itself calls:

```
/api/list_all/faksimil/<author-id>?exclude=text,parts,sourcedesc,errata,pages,content_vector,faksimil_sizes
```

It answers with one entry per title, including `endpagename` — the last page the
reader's pager counts to, which is what a download loops over — and
`startpagename`. Note that `page_count` is a *different* number: every scan,
covers included.

Finding it was a matter of asking the loaded page what it had already fetched,
with `(js/performance.getEntriesByType "resource")`. Try that before scraping
markup. Scraping is the worse option twice over here, because the server only
prerenders the Angular templates for some User-Agents: a plain `http/get` of a
catalog page comes back as an empty SPA shell, while curl gets a full one.

## Clojure conventions

- Edit Clojure forms with structural editing tools, never plain text edits.
- Verify in the REPL before committing to code.
- Pure core, imperative shell. Side effects and clock reads live in the task
  entry points; everything they call should be a function of its arguments.
- Definition order over forward declares.
- Keep functions small enough that CodeScene stays quiet; `download-book!` was
  split into `resolve-target` and `report-page!` for exactly this reason.

## Epupp reference

Epupp is the browser extension providing the REPL. Fuller docs live in
[PEZ/my-epupp-hq](https://github.com/PEZ/my-epupp-hq):

- [epupp-README.md](https://github.com/PEZ/my-epupp-hq/blob/HEAD/docs/epupp-README.md)
  — userscripts, manifests, bundled libraries, script timing
- [connecting-to-epupp.md](https://github.com/PEZ/my-epupp-hq/blob/HEAD/docs/connecting-to-epupp.md)
  — connection setup and troubleshooting
- [repl-fs-sync.md](https://github.com/PEZ/my-epupp-hq/blob/HEAD/docs/repl-fs-sync.md)
  — the filesystem REPL API

Source: [PEZ/epupp](https://github.com/PEZ/epupp). This repo uses only the REPL
half of Epupp — it writes no userscripts.
