(ns book
  "Turn the geometry-rich Litteraturbanken EDN into Markdown, then PDF/EPUB
   via pandoc.

   The downloader deliberately keeps each line's `left`/`right`/`top`, because
   that geometry is the only surviving record of the printed layout. Everything
   here is a pure reading of those coordinates:

     - a line indented past the page's median `left`  => starts a paragraph
     - a first line whose text recurs across pages    => running header, drop
     - a roman-numeral-only line                      => chapter heading

   Hyphenation is resolved by character class: a soft hyphen (U+00AD) is always
   a syllable break, while a plain '-' is a syllable break before a lowercase
   letter and a genuine compound before an uppercase one (Holstein-Gottorpska).

   The overlay's divs are not always printed lines: one line can arrive as
   several divs sharing a baseline, in an order that is not reading order, so
   `merge-line-segments` rebuilds the lines before anything else reads them."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]))

;; ---------------------------------------------------------------- pure core

(def default-gap-k
  "A gap wider than this fraction of the type size is a word space; anything
   narrower is the OCR having split a word.

   The two populations sit far apart \u2014 roughly 1px against 4\u20138px at 6\u20139px type,
   with nothing in between \u2014 so any threshold from 0.25 to 0.5 reads the same.
   Scaling by type size is what makes one constant work across the book."
  0.35)

(defn join-frags
  "Read a line's text from its OCR fragments, inserting a space only where the
   fragments stand too far apart to be a broken word."
  ([frags] (join-frags frags default-gap-k))
  ([frags k]
   (->> (partition 2 1 frags)
        (reduce (fn [acc [[_ left width size] [text left'] :as _pair]]
                  (str acc
                       (when (> (- left' (+ left width)) (* k size)) " ")
                       text))
                (or (ffirst frags) "")))))

(defn hydrate-line
  "Give a banked line the shape the layout functions read: its text, and the
   extent of the printed line."
  [{:keys [frags] :as line} k]
  (let [[_ left0 _ size0] (first frags)
        [_ leftn widthn] (last frags)]
    (assoc line
           :text (join-frags frags k)
           :left left0
           :right (when (and leftn widthn) (+ leftn widthn))
           :size size0)))

(def baseline-tol
  "Two overlay divs belong to one printed line when their tops agree to within
   this many pixels. Segments of a line share a baseline to a fraction of a
   pixel, while the closest distinct lines seen sit 5px apart, so there is room."
  2.0)

(defn- line-left
  "Where a banked line starts, from its leftmost fragment."
  [line]
  (some-> line :frags first (nth 1)))

(defn merge-line-segments
  "Rebuild printed lines from the overlay's divs.

   The OCR layer sometimes breaks one printed line into several divs sharing a
   baseline, and their document order is not reading order — on one page the tops
   run 507, 513, 531, 544 and then back to 531, 507. Grouping by baseline and
   reading the segments left to right restores both the line and the order."
  ([lines] (merge-line-segments lines baseline-tol))
  ([lines tol]
   (->> lines
        (sort-by :top)
        (reduce (fn [acc line]
                  (if (and (seq acc)
                           (<= (Math/abs (- (:top line) (:top (peek acc)))) tol))
                    (conj (pop acc) (update (peek acc) :segments conj line))
                    (conj acc {:top (:top line) :segments [line]})))
                [])
        (mapv (fn [{:keys [top segments]}]
                {:top top
                 :frags (into [] (mapcat :frags) (sort-by line-left segments))})))))

(defn- printed-lines
  "A page's printed lines: rebuilt from the overlay's divs, then read from their
   fragments."
  [lines k]
  (mapv #(hydrate-line % k) (merge-line-segments lines)))

(defn median [xs]
  (let [v (vec (sort xs))
        n (count v)]
    (when (pos? n) (nth v (quot n 2)))))

(def ^:private numeral-shape-re #"^[IVXLCJMivxlcjm.\s]+$")

(def ^:private canonical-roman-re #"^C{0,3}(XC|XL|L?X{0,3})(IX|IV|V?I{0,3})$")

(defn chapter-numeral
  "The decoded numeral if `text` reads as a chapter number, else nil.

   The scans misread roman numerals in consistent ways: three strokes `III`
   come back as `m`, `I` as `J`, and stray spaces and dots creep in — so
   `vm .`, `XL VI .` and `Lxxm .` are VIII, XLVI and LXXIII. Position (see
   `mark-structure`) is what makes decoding this loosely safe."
  [text]
  (let [t (str/trim (or text ""))]
    (when (and (seq t) (<= (count t) 12) (re-matches numeral-shape-re t))
      (let [n (-> t
                  str/upper-case
                  (str/replace #"[^IVXLCJM]" "")
                  (str/replace "J" "I")
                  (str/replace "M" "III"))]
        (when (and (seq n) (re-matches canonical-roman-re n)) n)))))

(defn norm-head
  "Normalize a first line for recurrence comparison: drop the page number and
   any non-letters, so `8 TILL LÄSAREN .` and `TILL LÄSAREN . 9` collapse."
  [t]
  (-> (or t "")
      (str/replace #"^\d+\s+" "")
      (str/replace #"\s+\d+$" "")
      (str/replace #"[^\p{L} ]" "")
      (str/replace #"\s+" " ")
      str/trim
      str/upper-case))

(defn page-lines
  "A page's lines in printed order."
  [page]
  (vec (sort-by :top (:lines page))))

(defn running-head-patterns
  "Normalized first-line texts that recur on `min-count`+ pages. Chapter markers
   never recur, so they are never caught by this."
  [pages & {:keys [min-count] :or {min-count 3}}]
  (->> pages
       (keep #(some-> (first (page-lines %)) :text norm-head not-empty))
       frequencies
       (keep (fn [[k v]] (when (>= v min-count) k)))
       set))

(defn page-number-offset
  "Most common (printed page number - sida) across first lines carrying a
   number, e.g. -32 for this volume."
  [pages]
  (->> pages
       (keep (fn [p]
               (let [t (:text (first (page-lines p)))
                     d (or (second (re-find #"^(\d+)\s+\S" (or t "")))
                           (second (re-find #"\s(\d+)$" (or t ""))))]
                 (when d (- (parse-long d) (:page p))))))
       frequencies
       (sort-by val >)
       ffirst))

(defn- running-head?
  [{:keys [patterns offset]} page text]
  (let [norm (norm-head text)
        num  (or (second (re-find #"^(\d+)\s+\S" (or text "")))
                 (second (re-find #"\s(\d+)$" (or text ""))))]
    (boolean
     (or (contains? patterns norm)
         (and num offset (<= (abs (- (parse-long num) (+ page offset))) 1))))))

(defn strip-running-head
  "Drop a page's first line when it is a running header."
  [ctx page]
  (let [ls (page-lines page)]
    (if (and (seq ls) (running-head? ctx (:page page) (:text (first ls))))
      (subvec ls 1)
      ls)))

(defn- line-leading
  "Median vertical step between consecutive lines."
  [lines]
  (median (map (fn [[a b]] (- (:top b) (:top a))) (partition 2 1 lines))))

(defn split-notes
  "Split a page into its body and its footnote block.

   Footnotes are set at the foot of the page in smaller type, and set tighter
   than the body. A run of at least two such lines is required, plus the tighter
   leading, because the OCR reports type size per line and reports it noisily:
   isolated body lines come back a point or two small at the body's own left and
   right margins, and a lone small line is far more often that noise than a note.

   The gap separating note from body looks like the obvious signal and is not
   usable — measured against the body's leading it runs anywhere from 0.7 to 1.6,
   so a note block often sits closer to the last body line than body lines sit to
   each other."
  [lines]
  (let [lines (vec lines)
        body-size (median (keep :size lines))
        small? (fn [l] (and body-size (:size l) (< (:size l) (* 0.9 body-size))))
        run (count (take-while small? (rseq lines)))
        start (- (count lines) run)
        body (subvec lines 0 start)
        body-lead (line-leading body)
        note-lead (when (> run 1) (line-leading (subvec lines start)))]
    (if (and (>= run 2) body-lead note-lead (< note-lead (* 0.85 body-lead)))
      {:body body :notes (subvec lines start)}
      {:body lines :notes []})))

(defn place-lines
  "Classify each line by geometry. Done per page: the overlay's coordinate
   origin differs from scan to scan, so only distances *within* a page mean
   anything.

   An indented line that still reaches the right margin opens a paragraph; an
   indented line falling well short of it is centered — a title."
  [lines indent]
  (let [med    (median (keep :left lines))
        rights (keep :right lines)
        maxr   (when (seq rights) (apply max rights))
        thr    (when med (+ med indent))]
    (mapv (fn [l]
            (let [indented? (boolean (and thr (:left l) (> (:left l) thr)))
                  short? (boolean (and maxr (:right l)
                                       (< (:right l) (- maxr (* 3 indent)))))]
              (assoc l
                     :para-start? indented?
                     :centered? (and indented? short?))))
          lines)))

(defn mark-structure
  "Classify a page's lines and, if it opens a chapter, fold the leading centered
   run into one heading.

   A chapter opener is recognised two ways, because the scans corrupt each
   signal on different pages: the run may start with a decodable numeral, or its
   title may be one of the book's running heads (a chapter's title reappears as
   the running head on its continuation pages). Either alone leaves gaps; taken
   together they cover the volume."
  [ctx lines & {:keys [indent] :or {indent 8}}]
  (let [placed (place-lines lines indent)
        lead (vec (take-while :centered? placed))
        numeral (chapter-numeral (:text (first lead)))
        title-lines (if numeral (subvec lead 1) lead)
        title (->> title-lines (map (comp str/trim :text)) (str/join " "))
        opener? (boolean (and (seq lead)
                              (seq title-lines)
                              (or numeral
                                  (contains? (:patterns ctx) (norm-head title)))))]
    (if-not opener?
      placed
      (into [(assoc (first lead)
                    :heading? true
                    :heading-text (str (when numeral (str numeral ". ")) title))]
            (concat (map #(assoc % :consumed? true) (rest lead))
                    (drop (count lead) placed))))))

(defn join-parts
  "Join a paragraph's lines, resolving end-of-line hyphenation."
  [parts]
  (reduce (fn [acc s]
            (cond
              (str/blank? acc) s
              (str/ends-with? acc "\u00ad") (str (subs acc 0 (dec (count acc))) s)
              (str/ends-with? acc "-") (if (re-find #"^\p{Lu}" s)
                                         (str acc s)
                                         (str (subs acc 0 (dec (count acc))) s))
              :else (str acc " " s)))
          ""
          parts))

(defn fix-spacing
  "Repair the OCR layer's spacing around punctuation, and neutralize the marks
   the OCR emits for characters it could not read: placeholder glyphs, which we
   drop, and stray backslashes, which we keep but make literal.

   A backslash is always a misread \u2014 the printed page has none \u2014 but repairing
   it would mean guessing the letter, so it stays visible as the OCR error it
   is. Left unescaped it would reach LaTeX as a control sequence."
  [s]
  (-> (or s "")
      (str/replace #"[\u25a0\u2666]" "")
      (str/replace "\\" "\\\\")
      (str/replace #"\s+([,.;:!?»])" "$1")
      (str/replace #"([«(])\s+" "$1")
      (str/replace #"\s+\)" ")")
      (str/replace #"\s{2,}" " ")
      str/trim))

(defn tighten-digits
  "Collapse OCR-spaced digit runs, e.g. `1 7 7 5` => `1775`. Headings only."
  [s]
  (str/replace (or s "") #"(?<=\d) (?=\d)" ""))

(defn notes->footnotes
  "A page's footnote block as pandoc inline footnotes, one per note. A note opens
   where a line is indented past the block's own left margin. Brackets in the
   text are escaped, or the first one would close the footnote early."
  [notes]
  (let [med (median (keep :left notes))]
    (->> notes
         (reduce (fn [acc l]
                   (if (or (empty? acc)
                           (and med (:left l) (> (:left l) (+ med 4))))
                     (conj acc [l])
                     (update acc (dec (count acc)) conj l)))
                 [])
         (mapv (fn [note-lines]
                 (str "^["
                      (-> (map :text note-lines)
                          join-parts
                          fix-spacing
                          (str/replace #"([\[\]])" "\\\\$1"))
                      "]"))))))

(defn lines->blocks
  "Fold a flat line sequence into {:type :heading|:para} blocks. A chapter
   numeral absorbs the centered title lines that follow it, and a page's
   footnotes attach to the paragraph that was open when the page ended."
  [lines]
  (loop [[l & more] lines
         cur nil
         out []]
    (if-not l
      (cond-> out cur (conj cur))
      (cond
        (:consumed? l)
        (recur more cur out)

        (:notes l)
        (recur more
               (update (or cur {:type :para :parts []}) :notes (fnil into []) (:notes l))
               out)

        (:heading? l)
        (recur more
               nil
               (cond-> out
                 cur (conj cur)
                 :always (conj {:type :heading :text (:heading-text l)})))

        (or (nil? cur) (:para-start? l))
        (recur more {:type :para :parts [(:text l)]} (cond-> out cur (conj cur)))

        :else
        (recur more (update cur :parts conj (:text l)) out)))))

(defn marked-page
  "A page's body lines, classified, with its footnote block appended as a
   sentinel that the block folding turns into pandoc footnotes."
  [ctx page]
  (let [{:keys [body notes]} (split-notes (strip-running-head ctx page))]
    (cond-> (mark-structure ctx body)
      (seq notes) (conj {:notes (notes->footnotes notes)}))))

(defn book->blocks
  "Whole book as blocks. Paragraphs flow across page boundaries, and each page's
   footnotes ride along with whichever paragraph was open when the page ended."
  [pages]
  (let [ctx {:patterns (running-head-patterns pages)
             :offset (page-number-offset pages)}]
    (->> pages
         (mapcat #(marked-page ctx %))
         lines->blocks)))

(defn escape-block-markers
  "Keep Markdown from re-reading the text as block syntax. Footnote marks like
   `*` and `* * *`, or a paragraph opening `1775.`, would otherwise become list
   items — and enough of them nested in a row overflows LaTeX."
  [s]
  (-> s
      (str/replace #"^([-*+>#])" "\\\\$1")
      (str/replace #"^(\d+)([.)])(\s)" "$1\\\\$2$3")))

(defn strip-note-markers
  "Drop the footnote reference digits the OCR reads as ordinary text.

   Only the unambiguous ones: a digit or two fastened straight onto a closing
   period, and a leading digit or two in front of a lowercase word, which is how
   a marker looks when it sits before text continuing from the previous page. A
   real sentence opens with a capital and a year carries four digits, so neither
   is at risk."
  [s]
  (-> (or s "")
      (str/replace #"\.(\d{1,2})(?=\s|$)" ".")
      (str/replace #"^\d{1,2}\s+(?=\p{Ll})" "")))

(defn block->markdown [{:keys [type text parts notes]}]
  (case type
    :heading (str "## " (-> text fix-spacing tighten-digits))
    :para (str (-> parts join-parts fix-spacing strip-note-markers escape-block-markers)
               (str/join notes))))

(defn yaml-front-matter [{:keys [title author lang]}]
  (str "---\n"
       "title: \"" title "\"\n"
       "author: \"" author "\"\n"
       "lang: " lang "\n"
       "---\n"))

(defn parse-ranges
  "\"21-32,478\" => #{21 22 ... 32 478}"
  [s]
  (let [s (str/trim (str (or s "")))]
    (when (seq s)
      (into #{}
            (mapcat (fn [part]
                      (let [[a b] (str/split (str/trim part) #"-")]
                        (if b
                          (range (parse-long a) (inc (parse-long b)))
                          [(parse-long a)]))))
            (str/split s #",")))))

(defn suspect-word?
  "Whether a word is one no printer set: a capital inside it, digits mixed among
   letters, or not a vowel in it.

   Punctuation is stripped before judging, words under three characters are left
   alone as too short to tell, and all-capitals is left alone as ordinary
   typography rather than failure."
  [word]
  (let [core (str/replace (or word "") #"^[^\p{L}\p{N}]+|[^\p{L}\p{N}]+$" "")]
    (boolean
     (and (>= (count core) 3)
          (or (and (not= core (str/upper-case core))
                   (re-find #"\p{L}\p{Lu}" core))
              (and (re-find #"\p{L}" core) (re-find #"\p{N}" core))
              (not (re-find #"(?i)[aeiouyåäö]" core)))))))

(defn page-quality
  "How much of a page's text reads as OCR failure rather than as words."
  [{:keys [page lines]}]
  (let [ws (->> lines
                (mapcat #(str/split (or (:text %) "") #"\s+"))
                (remove str/blank?))
        bad (count (filter suspect-word? ws))]
    {:page page
     :words (count ws)
     :suspect bad
     :pct (if (seq ws) (int (* 100 (/ bad (count ws)))) 0)}))

(defn book->markdown
  [pages {:keys [from to skip] :as meta}]
  (let [skipped (parse-ranges skip)
        sel (cond->> pages
              from (filter #(>= (:page %) from))
              to (filter #(<= (:page %) to))
              skipped (remove #(contains? skipped (:page %))))]
    (str (yaml-front-matter meta)
         "\n"
         (->> (book->blocks sel)
              (map block->markdown)
              (remove str/blank?)
              (str/join "\n\n"))
         "\n")))

;; ------------------------------------------------------------ imperative shell

(def ^:private banked-book-checks
  "What a file has to be for rendering it to mean anything, and what to say when
   it is not. Ordered: a later check may assume the earlier ones held."
  [{:holds? (fn [data] (and (map? data) (vector? (:pages data))))
    :complaint "does not look like a banked book; expected {:book {...} :pages [...]}"}
   {:holds? (fn [data] (contains? (->> data :pages (mapcat :lines) first) :frags))
    :complaint (str "was banked before OCR fragments were kept, so its word spacing "
                    "cannot be repaired")}])

(defn- check-banked!
  "Fail on a file this cannot render, naming the remedy."
  [in data]
  (when-let [{:keys [complaint]} (first (remove #((:holds? %) data) banked-book-checks))]
    (throw (ex-info (str in " " complaint ". Re-run `bb download-book`.") {:in in}))))

(defn read-book
  "Read a banked book, rebuilding its printed lines from the overlay's divs and
   each line's text from its fragments."
  ([in] (read-book in default-gap-k))
  ([in k]
   (let [data (edn/read-string (slurp in))]
     (check-banked! in data)
     (update data :pages
             (fn [pages] (mapv #(update % :lines printed-lines k) pages))))))

(defn- banked-books
  "Every book banked in `data/`, in a stable order."
  []
  (when (fs/exists? "data")
    (vec (sort (map str (fs/glob "data" "*.edn"))))))

(defn- missing-in! []
  (let [found (banked-books)]
    (throw (ex-info (str "Missing --in. Downloaded books: "
                         (if (seq found) (str/join ", " found) "none yet in data/"))
                    {:found found}))))

(defn render-defaults
  "What the book file already knows about itself. CLI options override these.

   Which pages to render is not among them: covers, plates and a printed table
   of contents are per-volume judgements the download cannot make, so `from`,
   `to` and `skip` stay explicit."
  [in {:keys [title author contributors]}]
  {:out-dir "build"
   :name (str (fs/strip-ext (fs/file-name in)))
   :title (or title "Untitled")
   :author (str/join ", " (remove str/blank? (into [author] (map :name) contributors)))
   :lang "sv"
   :format "both"})

(defn- pandoc! [args]
  (println "  pandoc" (str/join " " args))
  (let [{:keys [exit]} (apply p/shell {:continue true} "pandoc" args)]
    (when-not (zero? exit)
      (println "  pandoc failed, exit" exit))
    (zero? exit)))

(defn generate!
  "Render the EDN to Markdown, then to PDF and/or EPUB via pandoc."
  [opts]
  (let [in (or (:in opts) (missing-in!))
        {:keys [book pages]} (read-book in (or (:gap-k opts) default-gap-k))
        {:keys [out-dir] base :name fmt :format :as o} (merge (render-defaults in book) opts)
        md-path (str (fs/path out-dir (str base ".md")))
        markdown (book->markdown pages o)
        want (case fmt
               "pdf" #{:pdf}
               "epub" #{:epub}
               #{:pdf :epub})]
    (fs/create-dirs out-dir)
    (spit md-path markdown)
    (println (format "Markdown: %s (%d chars)" md-path (count markdown)))
    (cond-> {:md md-path}
      (:pdf want)
      (assoc :pdf (let [out (str (fs/path out-dir (str base ".pdf")))]
                    (when (pandoc! [md-path "-o" out "--pdf-engine=xelatex"
                                    "--toc" "--toc-depth=1"
                                    "-V" "documentclass=book" "-V" "geometry:margin=2.5cm"])
                      out)))

      (:epub want)
      (assoc :epub (let [out (str (fs/path out-dir (str base ".epub")))]
                     (when (pandoc! [md-path "-o" out "--toc" "--toc-depth=1"])
                       out))))))

(defn make-book
  "Task entry: render one banked book, or every book on the shelf with `--all`.

   `--all` renders every page of every book, since which pages to skip is a
   per-volume judgement: the way to see a freshly banked series end to end,
   before pruning covers and plates volume by volume."
  [opts]
  (let [ins (if (:all opts) (banked-books) [(or (:in opts) (missing-in!))])]
    (when (empty? ins) (missing-in!))
    (doseq [in ins]
      (let [{:keys [md pdf epub]} (generate! (assoc opts :in in))]
        (println "Done." (str/join ", " (remove nil? [md pdf epub])))))))

(defn ocr-report
  "Task entry: rank a banked book's pages by how much of their text reads as OCR
   failure, so the worst can be checked against the facsimile.

   The text layer is invisible in the reader, so a page can be perfectly legible
   on screen and still be banked as nonsense. This is how to find those pages."
  [opts]
  (let [in (or (:in opts) (missing-in!))
        {:keys [book pages]} (read-book in (or (:gap-k opts) default-gap-k))
        scored (->> pages (map page-quality) (filter #(pos? (:words %))))
        total (reduce + (map :words scored))
        bad (reduce + (map :suspect scored))]
    (println (format "%s — %d pages, %d of %d words read as OCR failure (%d%%)"
                     (or (:title book) in) (count scored) bad total
                     (if (pos? total) (int (* 100 (/ bad total))) 0)))
    (println)
    (println " page  words  suspect     %")
    (doseq [p (->> scored (sort-by :suspect >) (take (or (:worst opts) 15)))]
      (println (format "%5d  %5d  %7d  %4d" (:page p) (:words p) (:suspect p) (:pct p))))
    (println)
    (println "The reader shows the scan, not this text: check these pages against the facsimile.")
    scored))
