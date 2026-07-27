(ns litteraturbanken
  "Download an OCR'd Litteraturbanken facsimile book, page by page, via the
   Epupp browser nREPL relay, into an EDN file shaped

     {:book  {:title :author :contributors :url :page-count ...}
      :pages [{:page 1 :lines [...]} ...]}

   The book asks the reader which volume it is, so a download needs no
   arguments: the page count bounds the run, and the author and title in the
   URL name the output file. The `:book` map then travels with the pages, so
   rendering can title the PDF without being told.

   Inception: bb task --(nrepl client)--> relay :3339 --(websocket)--> browser
   Scittle REPL in the Litteraturbanken reader tab.

   The reader is an AngularJS SPA; navigation is client-side, so the browser
   REPL survives page changes. We drive Angular's $location to jump to a page,
   poll until it settles, then read the invisible OCR text layer (.overlay).

   We capture per-line *geometry*, not just text. The overlay's word spans carry
   `top`/`left`/`font-size` and `data-width`, which is the only record of the
   printed page's layout:

     - `left` above the page's baseline margin  => paragraph indent
     - `right` well short of the text block     => paragraph-final line
     - an outsized gap after the first line     => running header

   Text alone loses all of that, so acquisition keeps it and interpretation
   happens offline (pure functions over the EDN), letting us refine the
   heuristics without re-downloading the book.

   Browser code is written as quoted Clojure forms and serialized with `pr-str`
   at the edge (`browser-eval`), so it reads and edits like normal code.

   A second, browserless way in: `list-titles` asks the site's own catalog what
   an author has as facsimiles, which answers with each volume's page count and
   starting page \u2014 enough to plan a series without opening any of it."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.nrepl-client :as nrepl]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [book]))

(defn browser-eval
  "Serialize a Scittle `form` with pr-str, send it through the relay to the
   browser, and read the EDN result."
  [port form]
  (let [{:keys [vals]} (nrepl/eval-expr {:host "127.0.0.1" :port port :expr (pr-str form)})]
    (some-> vals first edn/read-string)))

(defn clean-lines
  "Drop fragments carrying no text, and lines left with no fragments."
  [lines]
  (->> lines
       (map #(update % :frags (fn [fs] (vec (remove (comp str/blank? first) fs)))))
       (remove #(empty? (:frags %)))
       vec))

(def ^:private translit
  {\å "a" \ä "a" \ö "o" \Å "a" \Ä "a" \Ö "o"
   \é "e" \è "e" \ü "u" \ø "o" \æ "ae" \ß "ss"})

(defn slug
  "Filename-safe stem: split CamelCase, fold Nordic letters to ASCII, kebab-case."
  [s]
  (let [split (str/replace (or s "") #"(?<=[a-z0-9])(?=[A-Z])" "-")
        ascii (apply str (map #(get translit % %) split))]
    (-> ascii
        str/lower-case
        (str/replace #"[^a-z0-9]+" "-")
        (str/replace #"^-+|-+$" ""))))

(defn book-slug
  "Filename stem from a reader path, e.g.

     /f\u00f6rfattare/HedvigElisabetCharlotta/titlar/Dagbok1/sida/11/faksimil
     => hedvig-elisabet-charlotta-dagbok1

   Matched on the segment preceding `/titlar/`, so it does not depend on how
   `f\u00f6rfattare` happens to be encoded."
  [path]
  (let [[_ author title] (re-find #"/([^/]+)/titlar/([^/]+)" (or path ""))]
    (not-empty (str/join "-" (remove str/blank? [(slug author) (slug title)])))))

(defn clean-title
  "The work's own title, out of the reader's document title:

     \u201dFersenska mordet\u201d sida 2 faksimil | Litteraturbanken
     => Fersenska mordet

   The site's decorative quotes go; any the title itself carries survive,
   because only a matched outer pair is stripped."
  [doc-title]
  (-> (or doc-title "")
      (str/replace #"\s*\|[^|]*$" "")
      (str/replace #"\s+sida\s+\d+\b.*$" "")
      str/trim
      (str/replace #"^([\u201d\u201c\"'])(.*)\1$" "$2")
      str/trim
      not-empty))

(defn book-meta
  "The book's identity as the reader page reports it.

   `people` holds every bare `/f\u00f6rfattare/{id}` link on the page, which is how
   the volume's author and its editors both appear. The one whose id matches the
   URL is the author; the rest are contributors."
  [{:keys [url path doc-title people]} total]
  (let [[_ author-id title-id] (re-find #"/([^/]+)/titlar/([^/]+)" (or path ""))
        by-id (into {} (map (juxt :id :name)) people)]
    {:title (clean-title doc-title)
     :author (get by-id author-id)
     :contributors (vec (remove #(= (:id %) author-id) people))
     :author-id author-id
     :title-id title-id
     :url url
     :page-count total}))

(def ^:private nav-template
  "Scittle form that drives Angular's $location to page `PAGE` (book-agnostic,
   deriving the target from the current path), returning the new path."
  '(let [inj    (.injector (js/angular.element js/document.body))
         loc    (.get inj "$location")
         rs     (.get inj "$rootScope")
         target (.replace (.path loc) #"/sida/\d+/" (str "/sida/" PAGE "/"))]
     (.path loc target)
     (.$apply rs)
     target))

(defn- nav-form [n]
  (walk/postwalk-replace {'PAGE n} nav-template))

(def ^:private probe-form
  "Scittle form: what the reader is actually showing, and a fingerprint of its
   text layer.

   `:shown` is the page number in the facsimile image's filename, which is the
   only trustworthy answer to which page is on screen. `:page`, the pager, is
   derived from the location we set ourselves, so it reads as the target the
   instant we ask for it \u2014 before the reader has moved, and even when the reader
   drops the page change entirely.

   `:fp` hashes the entire text layer rather than its opening, because pages that
   begin alike are common in a diary and pages that read alike are not."
  '(let [pt  (.-textContent (js/document.querySelector ".pages"))
         im  (js/document.querySelector "img.faksimil")
         src (if im (.-src im) "")
         ov  (js/document.querySelector ".overlay")
         t   (if ov (.-textContent ov) "")]
     {:page  (some-> (re-find #"^\d+" (or pt "")) js/parseInt)
      :total (some-> (re-find #"\d+$" (or pt "")) js/parseInt)
      :shown (some-> (re-find #"_(\d+)\.jpe?g" src) second js/parseInt)
      :len   (count t)
      :fp    (hash t)}))

(def ^:private meta-form
  "Scittle form: the page's own account of which book it is showing."
  '(let [txt (fn [el] (-> (or (.-textContent el) "")
                          (.replace (js/RegExp. "[\\s\\u00a0]+" "g") " ")
                          .trim))
         path (js/decodeURIComponent js/window.location.pathname)]
     {:url (str js/window.location.origin path)
      :path path
      :doc-title js/document.title
      :people (->> (js/document.querySelectorAll "a[href*='rfattare/']")
                   (keep (fn [a]
                           (let [href (js/decodeURIComponent (or (.getAttribute a "href") ""))
                                 m (.match href (js/RegExp. "^/[^/]+/([^/?#]+)$"))
                                 nm (txt a)]
                             (when (and m (seq nm))
                               {:id (aget m 1) :name nm}))))
                   distinct
                   vec)}))

(def ^:private read-form
  "Scittle form: each overlay line as its OCR fragments, `[text left width size]`.

   The layer wraps fragments, not words \u2014 `Konungen` can arrive as `K`, `onun`,
   `gen` \u2014 and separates them with markup whitespace, each ending in a nbsp. So
   reading the line's textContent invents a space at every break. We keep each
   fragment's own geometry instead and let the gaps say where the words are;
   `book/join-frags` does the reading."
  '(let [px (fn [s] (when (seq s) (js/parseFloat s)))]
     (mapv (fn [ln]
             (let [ws (.querySelectorAll ln "span.w")]
               {:top (when (pos? (.-length ws))
                       (px (.. (aget ws 0) -style -top)))
                :frags (mapv (fn [w]
                               [(-> (or (.-textContent w) "")
                                    (.replace (js/RegExp. "[\\s\\u00a0]+" "g") ""))
                                (px (.. w -style -left))
                                (js/parseFloat (or (.getAttribute w "data-width") "0"))
                                (px (.. w -style -fontSize))])
                             ws)}))
           (js/document.querySelectorAll ".overlay > div > div"))))

(defn fresh?
  "Is the reader really showing page `n`, text layer and all?

   Three things must hold: the facsimile image is page `n`'s, the text layer has
   stopped changing, and \u2014 unless the page carries no text at all \u2014 it is not
   still the text banked for the page before.

   The pager is deliberately ignored. It answers from the location we set, so it
   agrees immediately, and a probe pair taken while the reader lags is both
   perfectly stable and perfectly stale: that is how a run of pages used to be
   banked as copies of the one before it.

   The fingerprint has to cover the whole page. When it was the opening 60
   characters, two pages that began alike \u2014 a diary repeating its running header
   and date \u2014 could never satisfy this, and were banked empty however long we
   waited."
  [n banked-fp {:keys [shown len fp]} previous]
  (boolean (and (= shown n)
                previous
                (= len (:len previous))
                (= fp (:fp previous))
                (or (zero? len) (not= fp banked-fp)))))

(defn fetch-page!
  "Take the reader to page `n` and answer with {:page :total :fp :lines} once it
   is really showing it, or with :stale? and no lines if it never gets there.

   `banked-fp` is the fingerprint of the page banked just before this one \u2014 see
   `fresh?`. The navigation is re-sent every `renav` polls, because the reader
   drops a page change now and then, from the REPL as well as from a mouse; a
   repeat is what gets it moving."
  [port n banked-fp {:keys [poll-ms max-polls renav] :or {poll-ms 150 max-polls 90 renav 20}}]
  (browser-eval port (nav-form n))
  (loop [i 0 previous nil]
    (Thread/sleep poll-ms)
    (let [probe (browser-eval port probe-form)]
      (cond
        (fresh? n banked-fp probe previous)
        {:page n :total (:total probe) :fp (:fp probe)
         :lines (clean-lines (browser-eval port read-form))}

        (>= i max-polls)
        {:page n :total (:total probe) :fp banked-fp :stale? true :lines []}

        :else
        (do (when (zero? (mod (inc i) renav))
              (browser-eval port (nav-form n)))
            (recur (inc i) probe))))))

(defn- write-edn! [out data]
  (some-> (fs/parent out) fs/create-dirs)
  (spit out (with-out-str (pp/pprint data))))

(defn- resolve-target
  "Fill in what only the live reader can supply: how many pages this book has,
   who wrote it, and a filename derived from the author and title in its URL."
  [port {:keys [end out]}]
  (let [{:keys [total]} (browser-eval port probe-form)]
    (when-not total
      (throw (ex-info (str "Could not read the reader's page count. Is the tab on a "
                           "Litteraturbanken faksimil page, with Epupp connected?")
                      {:port port})))
    (let [raw (browser-eval port meta-form)]
      {:total total
       :end (or end total)
       :out (or out (str "data/" (or (book-slug (:path raw)) "book") ".edn"))
       :book (book-meta raw total)})))

(defn- report-page! [n end {:keys [lines stale?]}]
  (println (format "  page %d/%d  %d lines  %d fragments%s"
                   n end (count lines)
                   (reduce + (map (comp count :frags) lines))
                   (if stale? "  \u26a0 STALE, left empty" ""))))

(defn- bank-page
  "Bank page `n` into a download's running state: the pages so far, the
   fingerprint to judge the next page against, and which pages never rendered."
  [port end state n]
  (let [page (fetch-page! port n (:fp state) {})]
    (report-page! n end page)
    (cond-> (-> state
                (update :pages conj {:page n :lines (:lines page)})
                (assoc :fp (:fp page)))
      (:stale? page) (update :stale conj n))))

(defn- report-download!
  "Close a download with the two numbers that say whether it went well: how many
   pages carry text, and how many of those are actually different.

   A gap between them means the reader was serving pages it had already served,
   which is what silently duplicated whole runs of pages before `fresh?`."
  [{:keys [pages stale]} out]
  (let [texts (->> pages
                   (map #(->> % :lines (mapcat :frags) (map first) (apply str)))
                   (remove str/blank?))]
    (println (format "Done. %d pages, %d with text, %d distinct \u2192 %s"
                     (count pages) (count texts) (count (distinct texts)) out))
    (when (seq stale)
      (println (format "  \u26a0 %d pages never rendered and were banked empty: %s"
                       (count stale) (str/join ", " stale))))))

(defn download-book!
  "Loop pages start..end, collecting {:page :lines}, checkpointing every `every`
   pages, writing the final EDN to `out`. Returns {:pages :out :book :stale}.

   `end` defaults to the page count the reader reports, and `out` to a name
   derived from the author and title in the reader's URL, so downloading a
   different book needs no arguments at all."
  [{:keys [port start every] :or {port 3339 start 1 every 20} :as opts}]
  (let [{:keys [total end out book]} (resolve-target port opts)
        book (assoc book :range [start end] :downloaded (str (java.time.Instant/now)))
        save! (fn [acc] (write-edn! out {:book book :pages acc}))]
    (println (format "Downloading %s \u2014 pages %d\u2013%d of %d \u2192 %s"
                     (or (:title book) "book") start end total out))
    (loop [n start state {:pages [] :stale [] :fp nil}]
      (if (> n end)
        (do (save! (:pages state))
            (report-download! state out)
            {:pages (count (:pages state)) :out out :book book :stale (:stale state)})
        (let [state (bank-page port end state n)]
          (when (zero? (mod n every)) (save! (:pages state)))
          (recur (inc n) state))))))

(defn download
  "Task entry: parse CLI opts and download."
  [opts]
  (download-book! opts))

(def ^:private site "https://litteraturbanken.se")

(def ^:private reader-root
  "The reader lives under /f\u00f6rfattare, percent-encoded so the URLs we print
   are safe to paste anywhere."
  (str site "/f%C3%B6rfattare"))

(defn as-author-id
  "An author's id, given either the id itself or any Litteraturbanken URL that
   carries it."
  [s]
  (let [s (str/trim (or s ""))]
    (if (str/includes? s "/")
      (second (re-find #"/([^/]+)/titlar" (java.net.URLDecoder/decode s "UTF-8")))
      (not-empty s))))

(defn catalog-url
  "The site's own catalog of an author's facsimile volumes, asked for without the
   bulky per-page fields we have no use for."
  [author]
  (str site "/api/list_all/faksimil/" author
       "?author_type=main,scholar"
       "&exclude=text,parts,sourcedesc,errata,pages,content_vector,faksimil_sizes"
       "&sort_field=sortkey%7Casc&to=10000"))

(defn volume
  "A catalog entry as what it takes to bank it: which volume it is, how many
   pages a download will page through, where to open it, and the file it banks to.

   `endpagename` is the last page the reader's pager counts to, which is what a
   download loops over. `page_count` counts every scan, including the covers the
   pager leaves out, so it is not the number we want."
  [author {:keys [titlepath shorttitle title imprintyear page_count endpagename startpagename]}]
  {:title-id titlepath
   :title (or (clean-title (or (not-empty shorttitle) title)) titlepath)
   :year imprintyear
   :pages (or (parse-long (str endpagename)) page_count)
   :url (str reader-root "/" author "/titlar/" titlepath "/sida/" startpagename "/faksimil")
   :out (str "data/" (str/join "-" [(slug author) (slug titlepath)]) ".edn")})

(defn fetch-catalog!
  "What Litteraturbanken has by an author, as facsimiles: the author's name as the
   catalog spells it, and a volume map per title."
  [author]
  (let [{:keys [data]} (-> (catalog-url author) http/get :body (json/parse-string true))]
    {:author (-> data first :main_author :full_name)
     :volumes (mapv #(volume author %) data)}))

(defn- tab-author
  "Whoever the connected tab is reading, if the relay answers at all."
  [port]
  (try
    (as-author-id (browser-eval port '(js/decodeURIComponent js/window.location.pathname)))
    (catch Exception _ nil)))

(defn- resolve-author
  "The author to list: the one asked for, else whoever the connected tab is
   reading. Neither answering is a hard failure, because a guessed id would
   quietly list nothing at all."
  [port author]
  (or (as-author-id author)
      (tab-author port)
      (throw (ex-info (str "No author to list. Pass --author with a Litteraturbanken "
                           "author id or URL, or connect Epupp to a tab showing one.")
                      {:port port}))))

(defn- volume-report
  "A volume's two report lines: which volume it is, and the next command for it."
  [{:keys [title year pages url out banked?]}]
  [(format "%6d  %-4s  %s" pages (or year "") title)
   (str "        " (if banked?
                     (str "banked \u2014 bb make-book --in " out)
                     (str "to bank, open " url)))])

(defn- report-catalog!
  "Print the volumes with what to do with each."
  [author volumes]
  (println (format "%s \u2014 %d facsimile volumes, %d pages"
                   author (count volumes) (reduce + (map :pages volumes))))
  (println)
  (println " pages  year  volume")
  (doseq [v volumes, line (volume-report v)]
    (println line))
  (println)
  (println "To bank one: open it in the tab Epupp is connected to, then `bb download-book`."))

(defn list-titles
  "Task entry: report an author's facsimile volumes and their page counts, so
   banking a series is one download per volume rather than a hand-navigated hunt.

   The author may be an id or any Litteraturbanken URL; given neither, we ask the
   connected tab which author it is showing. Returns the volumes."
  [{:keys [port author] :or {port 3339}}]
  (let [id (resolve-author port author)
        {:keys [volumes] display-name :author} (fetch-catalog! id)
        volumes (mapv #(assoc % :banked? (fs/exists? (:out %))) volumes)]
    (if (seq volumes)
      (report-catalog! (or display-name id) volumes)
      (println (format "No facsimile volumes at Litteraturbanken for %s." id)))
    volumes))

(defn try-eval
  "`browser-eval`, but give up after `ms`.

   An eval sent while the page-side REPL is gone is never answered rather than
   refused, so asking plainly can wait forever. The waiting happens on a daemon
   thread so a lost question cannot outlive the run either."
  [port form ms]
  (let [answer (promise)]
    (doto (Thread. #(deliver answer (try (browser-eval port form)
                                        (catch Exception _ ::failed))))
      (.setDaemon true)
      (.start))
    (let [v (deref answer ms ::timeout)]
      (when-not (#{::timeout ::failed} v) v))))

(def ^:private goto-template
  "Send the tab to another volume, deferred past this eval's own response: a
   different volume is a fresh page load, which tears down the page-side REPL
   mid-answer if we navigate inline."
  '(js/setTimeout (fn [] (set! (.-location js/window) URL)) 50))

(defn- goto-form [url]
  (walk/postwalk-replace {'URL url} goto-template))

(defn- await-reader
  "The path the tab is on once it is reading `title-id` again, or nil if it never
   gets there. Each question is asked with a deadline, because through the page
   load there is nobody on the other side to answer it."
  [port title-id {:keys [poll-ms tries ask-ms] :or {poll-ms 2000 tries 40 ask-ms 4000}}]
  (loop [i 0]
    (let [path (try-eval port '(js/decodeURIComponent js/window.location.pathname) ask-ms)]
      (cond
        (some-> path (str/includes? (str "/titlar/" title-id "/"))) path
        (>= i tries) nil
        :else (do (Thread/sleep poll-ms) (recur (inc i)))))))

(defn goto-volume!
  "Take the tab to a volume and wait for its reader to answer again."
  [port {:keys [url title-id]} opts]
  (try-eval port (goto-form url) 5000)
  (await-reader port title-id opts))

(defn- bank-volume!
  "Bank one volume: take the tab there, then let `download-book!` read the page
   count and the filename off the reader, exactly as banking a single book does."
  [port {:keys [title title-id pages out] :as vol} opts]
  (println (format "\n=== %s \u2014 %d pages \u2192 %s" title pages out))
  (if-let [path (goto-volume! port vol opts)]
    (do (println (str "  reader on " path))
        (assoc (download-book! (assoc (select-keys opts [:every]) :port port))
               :title title :title-id title-id))
    (do (println "  the reader never came back; leaving this one unbanked")
        {:title title :title-id title-id :out out :failed :navigation})))

(defn- report-series!
  "Close the run with what got banked, and name whatever did not."
  [results]
  (let [{done false failed true} (group-by (comp boolean :failed) results)]
    (println (format "\nBanked %d volumes, %d pages."
                     (count done) (reduce + 0 (keep :pages done))))
    (doseq [{:keys [title failed]} failed]
      (println (format "  unbanked: %s (%s)" title (name failed))))))

(defn bank-series
  "Task entry: bank every facsimile volume an author has, one after another.

   Volumes already banked in `data/` are skipped unless `:force`, so a run that
   stopped halfway continues the series instead of starting it over.

   Each volume costs one page load and one reconnect wait, so this is slow by
   nature: it is the unattended version of banking a shelf, not a fast one."
  [{:keys [port author force] :or {port 3339} :as opts}]
  (let [id (resolve-author port author)
        {:keys [volumes] display-name :author} (fetch-catalog! id)
        todo (cond->> volumes
               (not force) (remove #(fs/exists? (:out %))))]
    (println (format "%s \u2014 %d of %d volumes to bank, %d pages"
                     (or display-name id) (count todo) (count volumes)
                     (reduce + 0 (keep :pages todo))))
    (let [results (mapv #(bank-volume! port % opts) todo)]
      (report-series! results)
      results)))

(defn load-series-recipe
  "Read a series recipe EDN map from `path`."
  [path]
  (let [data (edn/read-string (slurp path))]
    (when-not (map? data)
      (throw (ex-info (str path " is not a series recipe map.") {:path path :data data})))
    data))

(defn- title-matches?
  "Whether `title` contains `match` (case-insensitive). A blank match keeps all."
  [title match]
  (or (str/blank? match)
      (str/includes? (str/lower-case (str title))
                     (str/lower-case (str match)))))

(defn resolve-series-volumes
  "Catalog volumes for a recipe, in Litteraturbanken index order, with per-volume
   prune opts merged in.

   The recipe names an `:author` (Litteraturbanken id) and optional `:match`
   (substring of the catalog title). Optional `:volumes` is a map from catalog
   `title-id` to `{:from :to :skip}` overrides — not the volume list itself.
   Order always comes from the live catalog.

   Each result is ready for `book/generate-series!`: `:in`, `:title`, and any
   prune keys. Missing banked files are collected and reported as one error."
  [{:keys [author match] overrides :volumes :or {overrides {}} :as recipe}]
  (when (str/blank? author)
    (throw (ex-info "Series recipe needs :author (a Litteraturbanken author id)."
                    {:recipe recipe})))
  (when-not (map? overrides)
    (throw (ex-info "Recipe :volumes must be a map of title-id → {:from :to :skip}."
                    {:volumes overrides})))
  (let [{catalog-volumes :volumes author-name :author}
        (fetch-catalog! author)
        selected (filterv #(title-matches? (:title %) match) catalog-volumes)
        resolved (mapv (fn [{:keys [title-id title out]}]
                         (merge {:in out :title title :title-id title-id}
                                (get overrides title-id)))
                       selected)
        missing (vec (remove #(fs/exists? (:in %)) resolved))]
    (when (empty? selected)
      (throw (ex-info (str "No catalog volumes matched"
                           (if (str/blank? match) "." (str " match " (pr-str match) "."))
                           " Try `bb list-titles --author " author "`.")
                      {:author author :match match
                       :titles (mapv :title catalog-volumes)})))
    (when (seq missing)
      (throw (ex-info (str "Series needs banked volumes still missing from data/: "
                           (str/join ", " (map :title missing))
                           ". Bank with `bb bank-series --author " author "`.")
                      {:missing (mapv #(select-keys % [:title :in :title-id]) missing)})))
    {:author-name author-name
     :volumes resolved}))

(defn make-series
  "Task entry: render a series recipe to one Markdown + PDF/EPUB.

   The recipe (see `series/hedvig-dagbocker.edn`) chooses the author and an
   optional title match; the catalog supplies volume order. CLI opts override
   recipe fields for output (`:format`, `:out-dir`, `:title`, `:name`, …)."
  [{:keys [series] :as opts}]
  (when (str/blank? series)
    (throw (ex-info "Missing --series path to a recipe EDN (e.g. series/hedvig-dagbocker.edn)."
                    {:opts opts})))
  (let [recipe (load-series-recipe series)
        {:keys [author-name volumes]} (resolve-series-volumes recipe)
        series-opts (merge {:lang "sv" :format "both" :out-dir "build"
                            :name (or (:name recipe)
                                      (str (slug (:author recipe)) "-series"))
                            :title (:title recipe)
                            :author (or (:author-name recipe) author-name)}
                           (dissoc recipe :volumes :author :match :author-name)
                           (dissoc opts :series)
                           {:volumes volumes})]
    (println (format "%s — %d volumes in catalog order"
                     (:title series-opts) (count volumes)))
    (doseq [{:keys [title from to skip]} volumes]
      (println (format "  %s%s"
                       title
                       (cond-> ""
                         from (str " from " from)
                         to (str " to " to)
                         skip (str " skip " skip)))))
    (let [{:keys [md pdf epub]} (book/generate-series! series-opts)]
      (println "Done." (str/join ", " (remove nil? [md pdf epub])))
      {:md md :pdf pdf :epub epub :volumes volumes})))
