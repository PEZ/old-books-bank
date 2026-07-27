# old-books-bank

Turn OCR'd facsimile scans of old books into readable EPUB and PDF.

[Litteraturbanken](https://litteraturbanken.se) publishes scanned public-domain
Swedish literature. Its reader shows one page image at a time with an invisible
OCR text layer laid over it — good enough to read, awkward to *read through*.
This project banks those pages and rebuilds them as ebooks.

It works in two separate stages:

**Download** drives the reader from a Babashka task through a live browser REPL (Epupp/Scittle),
page by page, and stores each line's text *together with its geometry* — where
on the page it sits, how far it is indented, where it ends.

**Render** is pure functions over that EDN. The geometry is the only surviving
record of the printed layout, so paragraphs, chapter headings and end-of-line
hyphenation are all reconstructed from coordinates, then handed to pandoc.

Downloading needs a live browser and takes a while,
while interpretation is cheap and pure. Heuristics can be refined and re-run
endlessly without touching the network.

## Requirements

- [Babashka](https://babashka.org)
- [pandoc](https://pandoc.org), plus a LaTeX with `xelatex` for PDF output
  (xelatex is what handles the Swedish diacritics)
- The [Epupp](https://github.com/PEZ/epupp) extension running in something Chrome-ish or Firefox.

## Quick start

1. In the Epupp popup: **Relay** mode (not Direct). Websocket **3340**, nREPL **3339**.
   Open the book's `faksimil` page and click **Connect** (Epupp waits if the relay
   isn't up yet).
2. Start the relay:

```bash
bb browser-nrepl          # nREPL 3339, websocket 3340
```

For `download-book` alone, that's enough. For Calva or agent work, also:

3. In Calva: **Connect** with the **Epupp** sequence (TCP nREPL **3339** — not
   scittle/Direct; that hosts 3340 and fights the relay).
4. Optionally **Jack-in** Babashka for local `bb/` REPL and
   `(litteraturbanken/browser-eval …)`.

Then:

```bash
bb download-book          # whole book -> data/<author>-<title>.edn
bb make-book --in data/<author>-<title>.edn
```

`download-book` needs no arguments: it asks the reader which book it is showing,
takes the page count as the end of the run, and names the output file after the
author and title in the URL.

## Choosing what to render

The download is faithful — covers, plates, blank leaves and the printed table of
contents all come along. Which of those belong in the ebook is a per-volume
judgement, so `make-book` takes it as arguments:

```bash
bb make-book --in data/hedvig-elisabet-charlotta-dagbok1.edn --from 11 --skip 21-32
```

| Option | Meaning |
| --- | --- |
| `--from` / `--to` | First and last scan page to include |
| `--skip` | Pages to drop, e.g. `21-32,478` (pandoc rebuilds the TOC from headings) |
| `--format` | `pdf`, `epub`, or `both` (default) |
| `--title` / `--author` | Override what the download recorded |

Title, author and output name otherwise come from the EDN itself, so a plain
`--in` is usually enough. Run `bb tasks` for the full list.

## Checking the OCR

The text layer is invisible in the reader, so a page can be perfectly legible on
screen and still be banked as nonsense — the scan is what you were reading, and
nothing here can repair what the OCR never got right.

```bash
bb ocr-report --in data/hedvig-elisabet-charlotta-dagbok1.edn
```

That ranks the pages by how many words read as OCR failure — capitals mid-word,
digits among letters, no vowels — so the worst can be checked against the
facsimile. Printed registers and indexes score worst by some distance, ordinary
prose pages barely register.

## Layout

```
bb/
  relay.clj            # browser nREPL relay
  litteraturbanken.clj # acquisition: drive the reader, bank pages + geometry
  book.clj             # interpretation: geometry -> Markdown -> PDF/EPUB
data/                  # banked books, one EDN per volume (tracked)
build/                 # rendered output (git-ignored, regenerate any time)
```

A banked book is a single EDN file:

```clojure
{:book  {:title "..." :author "..." :url "..." :page-count 517 ...}
 :pages [{:page 1 :lines [{:top 120.0
                           :frags [["Konun" 96.0 22.4 9.0]   ; [text left width size]
                                   ["gen"  118.8 12.1 9.0]]}]}]}
```

Lines are stored as OCR *fragments*, because the text layer routinely splits a
word across several of them. Their positions are what say where the real word
boundaries are: a wide gap is a space, a narrow one is a broken word.
`make-book` reassembles the words on the way in.

How wide is wide has no fixed answer, not even per volume. The type is
justified, so the word spaces stretch and shrink line by line to reach the right
margin, while the gaps inside a split word stay narrow. Each printed line is
therefore read on its own: sort its gaps, find the widest step between them, and
if the step is convincing enough, everything above it is a space.

Some lines show no such step — they hold one long split word, or none at all.
Those borrow the reading of the page around them, and on a page where no line
found a step, which is what a volume the OCR kept whole looks like, every gap is
a space.

Nothing needs measuring or configuring per book. To check that a change to any
of this actually helped, ask the shelf:

```bash
bb spacing-report       # or --in data/one-book.edn
```

Each volume is scored on the share of its letters that land in words of four
letters or more that the *other* volumes know — the only yardstick here that
isn't fooled by Swedish, where `i` is a preposition and
`riddarhussekreterarens` is one word. The scores run low by construction, and
are worth comparing to each other and to yesterday's, not to 100.

Footnotes are recognised by their smaller, tighter-set type at the foot of a
page and emitted as proper footnotes, rather than being spliced into whatever
sentence the page break interrupted. Their reference digits, which the OCR reads
as ordinary text, are stripped where they are unambiguous.

## Banking another book

To see what else an author has, ask Litteraturbanken's catalog — no browser
needed:

```bash
bb list-titles --author HedvigElisabetCharlotta   # an id, or any Litteraturbanken URL
```

It lists every facsimile volume with the number of pages a download will page
through, marks the ones already banked, and prints the URL to open for the rest.
With Epupp connected it takes the author from the tab, so plain `bb list-titles`
usually does.

Then open a volume in the reader, run the two tasks, and find its `--from`/`--skip`
by skimming the generated Markdown.

A whole author is one command, left to run unattended:

```bash
bb bank-series --author HedvigElisabetCharlotta   # every volume, skipping banked ones
bb make-book --all                                # render the shelf
```

`bank-series` takes the tab from volume to volume itself, which costs a page load
and a reconnect each time — slow, but resumable: volumes already in `data/` are
skipped, so an interrupted run picks up where it stopped. `make-book --all`
renders every page of every book, since which front matter to prune is a
per-volume judgement best made from the rendered text.

To concatenate several volumes into one Markdown / PDF / EPUB — for example all
of Hedvig's diaries in the order they appear on her author page — write a small
recipe under `series/` and render it:

```bash
bb make-series --series series/hedvig-dagbocker.edn --format epub
```

The recipe names the Litteraturbanken author and an optional title `:match`
(substring). Volume order always comes from the live catalog; optional
`:volumes` is a map of catalog title-id → `{:from :to :skip}` for the same
pruning `make-book` does per volume. Each volume becomes a `#` heading so the
combined TOC nests chapters underneath.

Adding a source other than Litteraturbanken means a new acquisition namespace
beside `litteraturbanken.clj`; anything that can produce the EDN shape above
renders for free.

## Scope

Public-domain works only. Litteraturbanken's facsimiles are published as such,
but check the edition — an old text can carry a modern editor's apparatus that
is still in copyright.
