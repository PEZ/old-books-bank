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
`join-frags` calls a gap wider than `k` times the type size a space, and anything
narrower a broken word.

`read-book` hydrates each line through this, adding `:text`, `:left`, `:right`
and `:size`, so everything downstream sees the shape it always did.

### There is no universal word-space threshold

This project ran on a single constant, 0.35, on the stated grounds that gaps are
bimodal — 1px within a word against 4–8px between — with nothing near the
boundary. That holds for some volumes and is badly wrong for others. Measured
across ten banked books, the share of gaps too narrow to be spaces splits them
into two families with nothing in between:

| text layer | too-narrow gaps | books | threshold |
|---|---|---|---|
| splits words | 21–50% | *Fersenska mordet*, dagbok 3 | 0.40 |
| keeps words whole | 0.1–0.9% | the other eight | 0.20 |

Where the OCR does not break words, nearly every gap is a word space, and 0.35
closes about a fifth of them: the volume reads with words run together, which is
the symptom to recognise. Where it does break words, a low threshold shatters
them instead — dagbok 3 at 0.15 turns 18% of its tokens into single letters.

So the book is asked, not told: `gap-profile` measures the share and picks the
threshold, `bb calibrate` records it as `:gap-k` in the book's own metadata, and
`read-book` prefers, in order, `--gap-k`, the recorded value, then a fresh
measurement. Re-run `bb calibrate` after banking a volume.

Judge a change here by both failure modes at once. Tokens of 14 characters or
more approximate words glued together, single-character tokens approximate words
shattered; minimising their sum is what picked the two thresholds above. Neither
proxy knows Swedish, where long compounds and one-letter words are both ordinary,
so treat differences of one step (0.15 against 0.25) as noise rather than signal.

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
