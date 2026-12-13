(ns com.yakread.lib.readability
  "A port of @mozilla/readability 0.4.4 (Readability.js), running on com.yakread.lib.dom.

   The goal is to give exactly the same results as the JS library running on jsdom, so the
   code follows Readability.js closely, including its quirks. Function names match the JS
   method names, and comments from the original are kept where they explain why.

   Readability.js is Copyright (c) 2010 Arc90 Inc and licensed under the Apache License,
   Version 2.0: http://www.apache.org/licenses/LICENSE-2.0"
  (:require
   [cheshire.core :as cheshire]
   [clojure.string :as str]
   [com.yakread.lib.dom :as dom]
   [com.yakread.lib.url :as url])
  (:import
   [java.util.regex Matcher Pattern]))

;; ---------------------------------------------------------------------------
;; JS compatibility

;; JS's \s: WhiteSpace and LineTerminator. Java's \s is only [ \t\n\x0B\f\r].
(def ^:private ws "[\\t\\n\\x{B}\\f\\r \\x{A0}\\x{1680}\\x{2000}-\\x{200A}\\x{2028}\\x{2029}\\x{202F}\\x{205F}\\x{3000}\\x{FEFF}]")
(def ^:private non-ws "[^\\t\\n\\x{B}\\f\\r \\x{A0}\\x{1680}\\x{2000}-\\x{200A}\\x{2028}\\x{2029}\\x{202F}\\x{205F}\\x{3000}\\x{FEFF}]")

(defn- re
  "Compiles a regex written with JS conventions: \\s and \\S become JS whitespace classes."
  ([s] (re s 0))
  ([^String s flags]
   (Pattern/compile (-> s
                        (str/replace "\\s" ws)
                        (str/replace "\\S" non-ws))
                    (int flags))))

(def ^:private i Pattern/CASE_INSENSITIVE)

(defn- js-ws? [c]
  (let [c (int c)]
    (or (= c 9) (= c 10) (= c 11) (= c 12) (= c 13) (= c 32) (= c 0xA0) (= c 0x1680)
        (<= 0x2000 c 0x200A) (= c 0x2028) (= c 0x2029) (= c 0x202F) (= c 0x205F)
        (= c 0x3000) (= c 0xFEFF))))

(defn- trim
  "String.prototype.trim"
  ^String [^String s]
  (let [n (count s)
        start (loop [k 0] (if (and (< k n) (js-ws? (.charAt s k))) (recur (inc k)) k))
        end (loop [k n] (if (and (> k start) (js-ws? (.charAt s (dec k)))) (recur (dec k)) k))]
    (subs s start end)))

(defn- test? [^Pattern p s]
  (.find (.matcher p ^CharSequence (str s))))

(defn- js-split
  "String.prototype.split with a regex or string separator (no captures, no limit)."
  [^String s sep]
  (vec (if (string? sep)
         (.split s (Pattern/quote sep) -1)
         (.split ^Pattern sep s -1))))

(defn- replace-all [^String s ^Pattern p f]
  (let [m (.matcher p s)
        sb (StringBuffer.)]
    (while (.find m)
      (.appendReplacement m sb (Matcher/quoteReplacement (str (f m)))))
    (.appendTail m sb)
    (str sb)))

(defn- js-parse-int
  "parseInt(s, radix), returning nil for NaN."
  [s radix]
  (let [s (trim (str s))
        [sign s] (cond
                   (str/starts-with? s "-") [-1 (subs s 1)]
                   (str/starts-with? s "+") [1 (subs s 1)]
                   :else [1 s])
        s (if (and (= radix 16) (re-find #"^0[xX]" s)) (subs s 2) s)
        digits (re-find (if (= radix 16) #"^[0-9a-fA-F]+" #"^[0-9]+") s)]
    (when digits
      (* sign (.doubleValue (BigInteger. ^String digits (int radix)))))))

(defn- js-falsy? [x]
  (or (nil? x) (false? x) (= x "") (and (number? x) (or (zero? x) (Double/isNaN (double x))))))

;; ---------------------------------------------------------------------------
;; Constants

(def ^:private FLAG_STRIP_UNLIKELYS 0x1)
(def ^:private FLAG_WEIGHT_CLASSES 0x2)
(def ^:private FLAG_CLEAN_CONDITIONALLY 0x4)

(def ^:private DEFAULT_MAX_ELEMS_TO_PARSE 0)
(def ^:private DEFAULT_N_TOP_CANDIDATES 5)
(def ^:private DEFAULT_TAGS_TO_SCORE #{"SECTION" "H2" "H3" "H4" "H5" "H6" "P" "TD" "PRE"})
(def ^:private DEFAULT_CHAR_THRESHOLD 500)

(def REGEXPS
  {:unlikelyCandidates (re "-ad-|ai2html|banner|breadcrumbs|combx|comment|community|cover-wrap|disqus|extra|footer|gdpr|header|legends|menu|related|remark|replies|rss|shoutbox|sidebar|skyscraper|social|sponsor|supplemental|ad-break|agegate|pagination|pager|popup|yom-remote" i)
   :okMaybeItsACandidate (re "and|article|body|column|content|main|shadow" i)
   :positive (re "article|body|content|entry|hentry|h-entry|main|page|pagination|post|text|blog|story" i)
   :negative (re "-ad-|hidden|^hid$| hid$| hid |^hid |banner|combx|comment|com-|contact|foot|footer|footnote|gdpr|masthead|media|meta|outbrain|promo|related|scroll|share|shoutbox|sidebar|skyscraper|sponsor|shopping|tags|tool|widget" i)
   :byline (re "byline|author|dateline|writtenby|p-author" i)
   :normalize (re "\\s{2,}")
   :videos (re "\\/\\/(www\\.)?((dailymotion|youtube|youtube-nocookie|player\\.vimeo|v\\.qq)\\.com|(archive|upload\\.wikimedia)\\.org|player\\.twitch\\.tv)" i)
   :shareElements (re "(\\b|_)(share|sharedaddy)(\\b|_)" i)
   :tokenize (re "\\W+")
   :whitespace (re "^\\s*\\z")
   :hashUrl (re "^#[^\\n\\r\\x{2028}\\x{2029}]+")
   :srcsetUrl (re "(\\S+)(\\s+[\\d.]+[xw])?(\\s*(?:,|\\z))")
   :b64DataUrl (re "^data:\\s*([^\\s;,]+)\\s*;\\s*base64\\s*," i)
   ;; See: https://schema.org/Article
   :jsonLdArticleTypes (re "^Article|AdvertiserContentArticle|NewsArticle|AnalysisNewsArticle|AskPublicNewsArticle|BackgroundNewsArticle|OpinionNewsArticle|ReportageNewsArticle|ReviewNewsArticle|Report|SatiricalArticle|ScholarlyArticle|MedicalScholarlyArticle|SocialMediaPosting|BlogPosting|LiveBlogPosting|DiscussionForumPosting|TechArticle|APIReference\\z")})

(defn- regexp [k] (get REGEXPS k))

(def ^:private UNLIKELY_ROLES #{"menu" "menubar" "complementary" "navigation" "alert" "alertdialog" "dialog"})

(def ^:private DIV_TO_P_ELEMS #{"BLOCKQUOTE" "DL" "DIV" "IMG" "OL" "P" "PRE" "TABLE" "UL"})

(def ^:private ALTER_TO_DIV_EXCEPTIONS #{"DIV" "ARTICLE" "SECTION" "P"})

(def ^:private PRESENTATIONAL_ATTRIBUTES ["align" "background" "bgcolor" "border" "cellpadding" "cellspacing" "frame" "hspace" "rules" "style" "valign" "vspace"])

(def ^:private DEPRECATED_SIZE_ATTRIBUTE_ELEMS #{"TABLE" "TH" "TD" "HR" "PRE"})

;; The commented out elements qualify as phrasing content but tend to be
;; removed by readability when put into paragraphs, so we ignore them here.
(def ^:private PHRASING_ELEMS
  #{;; "CANVAS", "IFRAME", "SVG", "VIDEO",
    "ABBR" "AUDIO" "B" "BDO" "BR" "BUTTON" "CITE" "CODE" "DATA"
    "DATALIST" "DFN" "EM" "EMBED" "I" "IMG" "INPUT" "KBD" "LABEL"
    "MARK" "MATH" "METER" "NOSCRIPT" "OBJECT" "OUTPUT" "PROGRESS" "Q"
    "RUBY" "SAMP" "SCRIPT" "SELECT" "SMALL" "SPAN" "STRONG" "SUB"
    "SUP" "TEXTAREA" "TIME" "VAR" "WBR"})

;; These are the classes that readability sets itself.
(def ^:private CLASSES_TO_PRESERVE ["page"])

(def ^:private HTML_ESCAPE_MAP {"lt" "<" "gt" ">" "amp" "&" "quot" "\"" "apos" "'"})

;; ---------------------------------------------------------------------------
;; DOM helpers that mimic jsdom

(def ^:private svg-class-name
  "Stands in for the SVGAnimatedString that jsdom returns for an SVG element's className."
  ::svg-animated-string)

(defn- class-name [n]
  (cond
    (not (dom/element? n)) nil
    (= dom/svg-ns (dom/namespace-uri n)) svg-class-name
    :else (or (dom/get-attr n "class") "")))

(defn- class-name-str
  "String(node.className)"
  [n]
  (let [c (class-name n)]
    (if (= c svg-class-name) "[object SVGAnimatedString]" (str c))))

(defn- id [n]
  (or (dom/get-attr n "id") ""))

(defn- tag-name [n] (dom/tag-name n))

(defn- text-content [n] (dom/text-content n))

(defn- css-declarations
  "Parses a style attribute the way jsdom does (cssstyle + CSSOM, by parsing
   '#bogus{' + value + '}'), returning [name value] pairs or nil if CSSOM throws."
  [^String style]
  (let [token (str "#bogus{" style "}")
        n (count token)]
    (try
      (loop [k 0
             state :before-selector
             buffer ""
             decl-name nil
             paren-depth 0
             ;; the declarations of the current style rule, and the rules found so far
             decls []
             rules []
             parent-rule? false]
        (if (>= k n)
          (first rules)
          (let [c (.charAt token k)
                parse-error #(throw (ex-info "CSSOM parse error" {}))]
            (case c
              (\space \tab \return \newline \formfeed)
              (recur (inc k) state
                     (if (#{:selector :value :value-parenthesis :atRule :atBlock :conditionBlock} state)
                       (str buffer c) buffer)
                     decl-name paren-depth decls rules parent-rule?)

              (\" \')
              (let [end (loop [idx (inc k)]
                          (let [idx (inc (.indexOf token (str c) (int idx)))]
                            (cond
                              (zero? idx) (parse-error)
                              (= \\ (.charAt token (- idx 2))) (recur idx)
                              :else idx)))]
                (recur end (if (= state :before-value) :value state)
                       (str buffer (subs token k end))
                       decl-name paren-depth decls rules parent-rule?))

              \/
              (if (and (< (inc k) n) (= \* (.charAt token (inc k))))
                (let [idx (.indexOf token "*/" (int (+ k 2)))]
                  (if (= idx -1)
                    (parse-error)
                    (recur (+ idx 2) state buffer decl-name paren-depth decls rules parent-rule?)))
                (recur (inc k) state (str buffer c) decl-name paren-depth decls rules parent-rule?))

              \@
              (cond
                (.startsWith token "@media" k)
                (recur (+ k 6) :atBlock "" decl-name paren-depth decls rules parent-rule?)
                (.startsWith token "@supports" k)
                (recur (+ k 9) :conditionBlock "" decl-name paren-depth decls rules parent-rule?)
                (or (.startsWith token "@-moz-document" k) (.startsWith token "@host" k)
                    (.startsWith token "@import" k) (.startsWith token "@font-face" k)
                    (re-find #"^@(-(?:\w+-)+)?keyframes" (subs token k)))
                ;; Not reachable in practice from a style attribute that parses; give up
                ;; the way CSSOM's state machine eventually would.
                (parse-error)
                :else
                (recur (inc k) (if (= state :selector) :atRule state) (str buffer c)
                       decl-name paren-depth decls rules parent-rule?))

              \{
              (case state
                (:selector :atRule) (recur (inc k) :before-name "" decl-name paren-depth [] rules parent-rule?)
                (:atBlock :conditionBlock) (recur (inc k) :before-selector "" decl-name paren-depth decls rules true)
                (recur (inc k) state buffer decl-name paren-depth decls rules parent-rule?))

              \:
              (if (= state :name)
                (recur (inc k) :before-value "" (trim buffer) paren-depth decls rules parent-rule?)
                (recur (inc k) state (str buffer c) decl-name paren-depth decls rules parent-rule?))

              \(
              (case state
                :value (if (= (trim buffer) "expression")
                         (parse-error)
                         (recur (inc k) :value-parenthesis (str buffer c) decl-name 1 decls rules parent-rule?))
                :value-parenthesis (recur (inc k) state (str buffer c) decl-name (inc paren-depth) decls rules parent-rule?)
                (recur (inc k) state (str buffer c) decl-name paren-depth decls rules parent-rule?))

              \)
              (let [[state paren-depth] (if (= state :value-parenthesis)
                                          (let [d (dec paren-depth)]
                                            [(if (zero? d) :value state) d])
                                          [state paren-depth])]
                (recur (inc k) state (str buffer c) decl-name paren-depth decls rules parent-rule?))

              \!
              (if (and (= state :value) (.startsWith token "!important" k))
                (recur (+ k 10) state buffer decl-name paren-depth decls rules parent-rule?)
                (recur (inc k) state (str buffer c) decl-name paren-depth decls rules parent-rule?))

              \;
              (case state
                :value (recur (inc k) :before-name "" decl-name paren-depth
                              (conj decls [decl-name (trim buffer)]) rules parent-rule?)
                :atRule (recur (inc k) :before-selector "" decl-name paren-depth decls rules parent-rule?)
                (recur (inc k) state (str buffer c) decl-name paren-depth decls rules parent-rule?))

              \}
              (case state
                (:value :before-name :name)
                (let [decls (if (= state :value) (conj decls [decl-name (trim buffer)]) decls)]
                  (recur (inc k) :before-selector "" decl-name paren-depth [] (conj rules decls) parent-rule?))
                (:before-selector :selector)
                (if-not parent-rule?
                  (parse-error)
                  (recur (inc k) :before-selector "" decl-name paren-depth decls rules false))
                (recur (inc k) state buffer decl-name paren-depth decls rules parent-rule?))

              (let [state (case state
                            :before-selector :selector
                            :before-name :name
                            :before-value :value
                            state)]
                (recur (inc k) state (str buffer c) decl-name paren-depth decls rules parent-rule?))))))
      (catch clojure.lang.ExceptionInfo _
        nil))))

(defn- style-display
  "node.style.display in jsdom, or nil when the node has no style (like MathML elements)."
  [n]
  (when (#{dom/html-ns dom/svg-ns} (dom/namespace-uri n))
    (let [style (dom/get-attr n "style")
          decls (when style (css-declarations style))]
      (or (some (fn [[k v]]
                  (when (= "display" (str/lower-case (str k))) v))
                (reverse decls))
          ""))))

(defn- document-uri [ctx] (:document-uri ctx))

(defn- base-uri
  "document.baseURI"
  [{:keys [doc] :as ctx}]
  (let [fallback (document-uri ctx)
        base-el (some #(when (dom/has-attr? % "href") %) (dom/elements-by-tag doc "base"))]
    (if-some [href (some-> base-el (dom/get-attr "href"))]
      (or (url/href href fallback) fallback)
      fallback)))

(defn- img-src
  "HTMLImageElement.src: the src attribute resolved against the document's base URL."
  [ctx el]
  (if-some [v (dom/get-attr el "src")]
    (if (= v "")
      ""
      (or (url/href v (base-uri ctx)) v))
    ""))

;; ---------------------------------------------------------------------------
;; The node.readability expando, and other per-node state

(defn- readability-data
  "node.readability: a double[1] holding contentScore, or nil."
  ^doubles [n]
  (.get (dom/props n) "readability"))

(defn- content-score ^double [n]
  (aget (readability-data n) 0))

(defn- set-content-score! [n ^double score]
  (aset (readability-data n) 0 score))

(defn- flag-active? [ctx flag]
  (pos? (bit-and @(:flags ctx) flag)))

(defn- remove-flag! [ctx flag]
  (vswap! (:flags ctx) #(bit-and % (bit-not flag))))

;; ---------------------------------------------------------------------------
;; The algorithm

(defn- remove-nodes!
  "Iterates over a node list (backwards), calls filter-fn for each node and removes the node
   if the function returned true. Without filter-fn, removes all the nodes."
  ([nodes] (remove-nodes! nodes nil))
  ([nodes filter-fn]
   (doseq [node (rseq (vec nodes))]
     (when (dom/parent node)
       (when (or (nil? filter-fn) (filter-fn node))
         (dom/remove! node))))))

(defn- set-node-tag!
  "_setNodeTag, for a jsdom document: creates a new element and moves everything over."
  [node tag]
  (let [replacement (dom/create-element tag)]
    (doseq [c (vec (dom/child-nodes node))]
      (dom/append-child! replacement c))
    (dom/replace-child! (dom/parent node) replacement node)
    (when-some [data (readability-data node)]
      (.put (dom/props replacement) "readability" data))
    (doseq [[k v] (dom/attributes node)]
      (try
        (dom/set-attr! replacement k v)
        (catch clojure.lang.ExceptionInfo _
          ;; it's possible for setAttribute() to throw if the attribute name
          ;; isn't a valid XML Name. Such attributes can however be parsed from
          ;; source in HTML docs, see https://github.com/whatwg/html/issues/4275,
          ;; so we can hit them here and then throw. We don't care about such
          ;; attributes so we ignore them.
          nil)))
    replacement))

(defn- replace-node-tags! [nodes tag]
  (doseq [node nodes]
    (set-node-tag! node tag)))

(defn- clean-classes! [ctx node]
  (let [preserve (set (:classes-to-preserve ctx))
        class-attr (->> (js-split (or (dom/get-attr node "class") "") (re "\\s+"))
                        (filter preserve)
                        (str/join " "))]
    (if (not= "" class-attr)
      (dom/set-attr! node "class" class-attr)
      (dom/remove-attr! node "class"))
    (loop [child (dom/first-element-child node)]
      (when child
        (clean-classes! ctx child)
        (recur (dom/next-element-sibling child))))))

(defn- fix-relative-uris! [ctx article-content]
  (let [base (base-uri ctx)
        document-uri (document-uri ctx)
        to-absolute-uri (fn [^String uri]
                          ;; Leave hash links alone if the base URI matches the document URI:
                          (if (and (= base document-uri) (str/starts-with? uri "#"))
                            uri
                            (or (url/href uri base) uri)))]
    (doseq [link (dom/elements-by-tag article-content "a")
            :let [href (dom/get-attr link "href")]
            :when (not-empty href)]
      (if (str/starts-with? href "javascript:")
        ;; Remove links with javascript: URIs, since they won't work after scripts have
        ;; been removed from the page.
        (let [kids (dom/child-nodes link)]
          (if (and (= 1 (count kids)) (dom/text? (first kids)))
            ;; if the link only contains simple text content, it can be converted to a text node
            (dom/replace-child! (dom/parent link) (dom/create-text (text-content link)) link)
            ;; if the link has multiple children, they should all be preserved
            (let [container (dom/create-element "span")]
              (doseq [c (vec kids)]
                (dom/append-child! container c))
              (dom/replace-child! (dom/parent link) container link))))
        (dom/set-attr! link "href" (to-absolute-uri href))))
    (doseq [media (dom/elements-by-tag article-content ["img" "picture" "figure" "video" "audio" "source"])]
      (let [src (dom/get-attr media "src")
            poster (dom/get-attr media "poster")
            srcset (dom/get-attr media "srcset")]
        (when (not-empty src)
          (dom/set-attr! media "src" (to-absolute-uri src)))
        (when (not-empty poster)
          (dom/set-attr! media "poster" (to-absolute-uri poster)))
        (when (not-empty srcset)
          (dom/set-attr! media "srcset"
                         (replace-all srcset (regexp :srcsetUrl)
                                      (fn [^Matcher m]
                                        (str (to-absolute-uri (.group m 1))
                                             (or (.group m 2) "")
                                             (.group m 3))))))))))

(declare is-element-without-content? has-single-tag-inside-element? get-next-node
         remove-and-get-next)

(defn- simplify-nested-elements! [article-content]
  (loop [node article-content]
    (when node
      (if (and (dom/parent node)
               (#{"DIV" "SECTION"} (tag-name node))
               (not (str/starts-with? (id node) "readability")))
        (cond
          (is-element-without-content? node)
          (recur (remove-and-get-next node))

          (or (has-single-tag-inside-element? node "DIV")
              (has-single-tag-inside-element? node "SECTION"))
          (let [child (first (dom/children node))]
            (doseq [[k v] (dom/attributes node)]
              (dom/set-attr! child k v))
            (dom/replace-child! (dom/parent node) child node)
            (recur child))

          :else (recur (get-next-node node false)))
        (recur (get-next-node node false))))))

(defn- get-inner-text
  "Get the inner text of a node: textContent, trimmed, with excess whitespace collapsed
   (unless normalize-spaces is false)."
  ([e] (get-inner-text e true))
  ([e normalize-spaces]
   (let [text (trim (text-content e))]
     (if normalize-spaces
       (str/replace text (regexp :normalize) " ")
       text))))

(defn- word-count [s]
  (count (js-split s (re "\\s+"))))

(defn- get-article-title [{:keys [doc]}]
  (let [title-el (when-not (= "svg" (some-> (dom/document-element doc) dom/local-name))
                   (some #(when (= dom/html-ns (dom/namespace-uri %)) %)
                         (dom/elements-by-tag doc "title")))
        orig-title (trim (-> (if title-el
                               (apply str (map dom/data (filter dom/text? (dom/child-nodes title-el))))
                               "")
                             (str/replace #"^[\t\n\f\r ]+|[\t\n\f\r ]+$" "")
                             (str/replace #"[\t\n\f\r ]+" " ")))
        separators " [\\|\\-\\\\\\/>»] "
        [cur-title had-hierarchical-separators]
        (cond
          ;; If there's a separator in the title, first remove the final part
          (test? (re separators) orig-title)
          (let [hierarchical (test? (re " [\\\\\\/>»] ") orig-title)
                cur-title (str/replace orig-title (re "(.*)[\\|\\-\\\\\\/>»] .*" i) "$1")
                ;; If the resulting title is too short (3 words or fewer), remove
                ;; the first part instead:
                cur-title (if (< (word-count cur-title) 3)
                            (str/replace orig-title (re "[^\\|\\-\\\\\\/>»]*[\\|\\-\\\\\\/>»](.*)" i) "$1")
                            cur-title)]
            [cur-title hierarchical])

          (str/includes? orig-title ": ")
          ;; Check if we have an heading containing this exact string, so we
          ;; could assume it's the full title.
          (let [headings (concat (dom/elements-by-tag doc "h1") (dom/elements-by-tag doc "h2"))
                trimmed-title (trim orig-title)
                match (some #(= (trim (text-content %)) trimmed-title) headings)]
            ;; If we don't, let's extract the title out of the original title string.
            [(if match
               orig-title
               (let [cur-title (subs orig-title (inc (str/last-index-of orig-title ":")))]
                 (cond
                   ;; If the title is now too short, try the first colon instead:
                   (< (word-count cur-title) 3)
                   (subs orig-title (inc (str/index-of orig-title ":")))
                   ;; But if we have too many words before the colon there's something weird
                   ;; with the titles and the H tags so let's just use the original title instead
                   (> (word-count (subs orig-title 0 (str/index-of orig-title ":"))) 5)
                   orig-title
                   :else cur-title)))
             false])

          (or (> (count orig-title) 150) (< (count orig-title) 15))
          (let [h-ones (dom/elements-by-tag doc "h1")]
            [(if (= 1 (count h-ones))
               (get-inner-text (first h-ones))
               orig-title)
             false])

          :else [orig-title false])
        cur-title (str/replace (trim cur-title) (regexp :normalize) " ")
        ;; If we now have 4 words or fewer as our title, and either no
        ;; 'hierarchical' separators (\, /, > or ») were found in the original
        ;; title or we decreased the number of words by more than 1 word, use
        ;; the original title.
        cur-title-word-count (word-count cur-title)]
    (if (and (<= cur-title-word-count 4)
             (or (not had-hierarchical-separators)
                 (not= cur-title-word-count
                       (dec (word-count (str/replace orig-title (re "[\\|\\-\\\\\\/>»]+") ""))))))
      orig-title
      cur-title)))

(defn- next-node
  "Finds the next node, starting from the given node, and ignoring whitespace in between.
   If the given node is an element, the same node is returned."
  [node]
  (loop [next* node]
    (if (and next*
             (not (dom/element? next*))
             (test? (regexp :whitespace) (str (text-content next*))))
      (recur (dom/next-sibling next*))
      next*)))

(defn- is-phrasing-content? [node]
  (or (dom/text? node)
      (contains? PHRASING_ELEMS (tag-name node))
      (and (#{"A" "DEL" "INS"} (tag-name node))
           (every? is-phrasing-content? (vec (dom/child-nodes node))))))

(defn- is-whitespace? [node]
  (or (and (dom/text? node) (= 0 (count (trim (text-content node)))))
      (and (dom/element? node) (= "BR" (tag-name node)))))

(defn- replace-brs!
  "Replaces 2 or more successive <br> elements with a single <p>. Whitespace between <br>
   elements are ignored. For example:
     <div>foo<br>bar<br> <br><br>abc</div>
   will become:
     <div>foo<br>bar<p>abc</p></div>"
  [elem]
  (doseq [br (dom/elements-by-tag elem "br")]
    ;; If we find a <br> chain, remove the <br>s until we hit another node or
    ;; non-whitespace. This leaves behind the first <br> in the chain (which will be
    ;; replaced with a <p> later).
    (let [replaced (loop [next* (dom/next-sibling br)
                          replaced false]
                     (let [next* (next-node next*)]
                       (if (and next* (= "BR" (tag-name next*)))
                         (let [br-sibling (dom/next-sibling next*)]
                           (dom/remove! next*)
                           (recur br-sibling true))
                         replaced)))]
      ;; If we removed a <br> chain, replace the remaining <br> with a <p>. Add all
      ;; sibling nodes as children of the <p> until we hit another <br> chain.
      (when replaced
        (let [p (dom/create-element "p")]
          (dom/replace-child! (dom/parent br) p br)
          (loop [next* (dom/next-sibling p)]
            (when next*
              ;; If we've hit another <br><br>, we're done adding children to this <p>.
              (when-not (and (= "BR" (tag-name next*))
                             (let [next-elem (next-node (dom/next-sibling next*))]
                               (and next-elem (= "BR" (tag-name next-elem)))))
                (when (is-phrasing-content? next*)
                  ;; Otherwise, make this node a child of the new <p>.
                  (let [sibling (dom/next-sibling next*)]
                    (dom/append-child! p next*)
                    (recur sibling))))))
          (while (and (dom/last-child p) (is-whitespace? (dom/last-child p)))
            (dom/remove! (dom/last-child p)))
          (when (= "P" (tag-name (dom/parent p)))
            (set-node-tag! (dom/parent p) "DIV")))))))

(defn- prep-document!
  "Prepare the HTML document for readability to scrape it. This includes things like
   stripping javascript, CSS, and handling terrible markup."
  [{:keys [doc]}]
  ;; Remove all style tags in head
  (remove-nodes! (dom/elements-by-tag doc "style"))
  (when-some [body (dom/body doc)]
    (replace-brs! body))
  (replace-node-tags! (dom/elements-by-tag doc "font") "SPAN"))

(defn- get-class-weight
  "Get an elements class/id weight. Uses regular expressions to tell if this element looks
   good or bad."
  [ctx e]
  (if-not (flag-active? ctx FLAG_WEIGHT_CLASSES)
    0
    (let [cls (class-name e)
          eid (id e)]
      (cond-> 0
        ;; Look for a special classname
        (and (string? cls) (not= cls "") (test? (regexp :negative) cls)) (- 25)
        (and (string? cls) (not= cls "") (test? (regexp :positive) cls)) (+ 25)
        ;; Look for a special ID
        (and (not= eid "") (test? (regexp :negative) eid)) (- 25)
        (and (not= eid "") (test? (regexp :positive) eid)) (+ 25)))))

(defn- initialize-node!
  "Initialize a node with the readability object. Also checks the className/id for special
   names to add to its score."
  [ctx node]
  (let [score (case (tag-name node)
                "DIV" 5
                ("PRE" "TD" "BLOCKQUOTE") 3
                ("ADDRESS" "OL" "UL" "DL" "DD" "DT" "LI" "FORM") -3
                ("H1" "H2" "H3" "H4" "H5" "H6" "TH") -5
                0)]
    (.put (dom/props node) "readability"
          (double-array [(+ (double score) (double (get-class-weight ctx node)))]))))

(defn- get-next-node
  "Traverse the DOM from node to node, starting at the node passed in. Pass true for the
   second parameter to indicate this node itself (and its kids) are going away, and we want
   the next node over.

   Calling this in a loop will traverse the DOM depth-first."
  [node ignore-self-and-kids]
  (or
   ;; First check for kids if those aren't being ignored
   (when-not ignore-self-and-kids
     (dom/first-element-child node))
   ;; Then for siblings...
   (dom/next-element-sibling node)
   ;; And finally, move up the parent chain *and* find a sibling (because this is
   ;; depth-first traversal, we will have already seen the parent nodes themselves).
   (loop [node (dom/parent node)]
     (cond
       (nil? node) nil
       (dom/next-element-sibling node) (dom/next-element-sibling node)
       :else (recur (dom/parent node))))))

(defn- remove-and-get-next [node]
  (let [next-node* (get-next-node node true)]
    (dom/remove! node)
    next-node*))

(defn- text-similarity
  "compares second text to first one: 1 = same text, 0 = completely different text. Splits
   both texts into words and then finds words that are unique in second text; the result is
   given by the lower length of unique parts."
  [^String text-a ^String text-b]
  (let [tokenize #(filterv not-empty (js-split (str/lower-case %) (regexp :tokenize)))
        tokens-a (tokenize text-a)
        tokens-b (tokenize text-b)]
    (if (or (empty? tokens-a) (empty? tokens-b))
      0
      (let [a-set (set tokens-a)
            uniq-tokens-b (remove a-set tokens-b)
            distance-b (/ (double (count (str/join " " uniq-tokens-b)))
                          (double (count (str/join " " tokens-b))))]
        (- 1 distance-b)))))

(defn- is-valid-byline?
  "Check whether the input string could be a byline: whether the input is a string, and
   whether the length is less than 100 chars."
  [byline]
  (if (string? byline)
    (let [byline (trim byline)]
      (and (> (count byline) 0) (< (count byline) 100)))
    false))

(defn- check-byline! [ctx node match-string]
  (if @(:article-byline ctx)
    false
    (let [rel (dom/get-attr node "rel")
          itemprop (dom/get-attr node "itemprop")]
      (if (and (or (= rel "author")
                   (and (not-empty itemprop) (str/includes? itemprop "author"))
                   (test? (regexp :byline) match-string))
               (is-valid-byline? (text-content node)))
        (do (vreset! (:article-byline ctx) (trim (text-content node)))
            true)
        false))))

(defn- get-node-ancestors
  ([node] (get-node-ancestors node 0))
  ([node max-depth]
   (loop [node node
          k 0
          ancestors []]
     (if-some [p (dom/parent node)]
       (let [ancestors (conj ancestors p)
             k (inc k)]
         (if (and (pos? max-depth) (= k max-depth))
           ancestors
           (recur p k ancestors)))
       ancestors))))

(defn- has-ancestor-tag?
  "Check if a given node has one of its ancestor tag name matching the provided one."
  ([node tag-name*] (has-ancestor-tag? node tag-name* 0 nil))
  ([node tag-name* max-depth filter-fn]
   (let [max-depth (if (zero? max-depth) 3 max-depth)
         tag-name* (str/upper-case tag-name*)]
     (loop [node node
            depth 0]
       (if-some [p (dom/parent node)]
         (cond
           (and (> max-depth 0) (> depth max-depth)) false
           (and (= tag-name* (tag-name p)) (or (nil? filter-fn) (filter-fn p))) true
           :else (recur p (inc depth)))
         false)))))

(defn- has-single-tag-inside-element?
  "Check if this node has only whitespace and a single element with given tag. Returns false
   if the DIV node contains non-empty text nodes or if it contains no element with given tag
   or more than 1 element."
  [element tag]
  (let [children (dom/children element)]
    (and (= 1 (count children))
         (= tag (tag-name (first children)))
         ;; And there should be no text nodes with real content
         (not (some (fn [node]
                      (and (dom/text? node)
                           (let [t (text-content node)]
                             (and (pos? (count t)) (not (js-ws? (.charAt ^String t (dec (count t)))))))))
                    (vec (dom/child-nodes element)))))))

(defn- is-element-without-content? [node]
  (and (dom/element? node)
       (= 0 (count (trim (text-content node))))
       (let [n (dom/element-child-count node)]
         (or (= n 0)
             (= n (+ (count (dom/elements-by-tag node "br"))
                     (count (dom/elements-by-tag node "hr"))))))))

(defn- has-child-block-element?
  "Determine whether element has any children block level elements."
  [element]
  (some (fn [node]
          (or (contains? DIV_TO_P_ELEMS (tag-name node))
              (has-child-block-element? node)))
        (vec (dom/child-nodes element))))

(defn- get-link-density
  "Get the density of links as a percentage of the content: the amount of text that is
   inside a link divided by the total text in the node."
  [element]
  (let [text-length (count (get-inner-text element))]
    (if (= text-length 0)
      0.0
      (let [link-length (reduce (fn [acc link-node]
                                  (let [href (dom/get-attr link-node "href")
                                        coefficient (if (and (not-empty href) (test? (regexp :hashUrl) href)) 0.3 1.0)]
                                    (+ acc (* (count (get-inner-text link-node)) coefficient))))
                                0.0
                                (dom/elements-by-tag element "a"))]
        (/ link-length (double text-length))))))

(defn- is-probably-visible? [node]
  ;; Have to null-check node.style and node.className.indexOf to deal with SVG and MathML nodes.
  (let [display (style-display node)
        cls (class-name node)]
    (and (or (nil? display) (not= display "none"))
         (not (dom/has-attr? node "hidden"))
         ;; check for "fallback-image" so that wikimedia math images are displayed
         (or (not (dom/has-attr? node "aria-hidden"))
             (not= (dom/get-attr node "aria-hidden") "true")
             (and (string? cls) (not= cls "") (str/includes? cls "fallback-image"))))))

(defn- header-duplicates-title?
  "Check if this node is an H1 or H2 element whose content is mostly the same as the article
   title."
  [ctx node]
  (if-not (#{"H1" "H2"} (tag-name node))
    false
    (let [heading (get-inner-text node false)]
      (> (text-similarity @(:article-title ctx) heading) 0.75))))

(defn- clean-styles!
  "Remove the style attribute on every e and under."
  [e]
  (when-not (or (nil? e) (= "svg" (str/lower-case (tag-name e))))
    ;; Remove `style` and deprecated presentational attributes
    (doseq [attr PRESENTATIONAL_ATTRIBUTES]
      (dom/remove-attr! e attr))
    (when (contains? DEPRECATED_SIZE_ATTRIBUTE_ELEMS (tag-name e))
      (dom/remove-attr! e "width")
      (dom/remove-attr! e "height"))
    (loop [cur (dom/first-element-child e)]
      (when cur
        (clean-styles! cur)
        (recur (dom/next-element-sibling cur))))))

(defn- get-row-and-column-count
  "Return how many rows and columns this table has."
  [table]
  (reduce (fn [{:keys [rows columns]} tr]
            (let [rowspan (some-> (not-empty (dom/get-attr tr "rowspan")) (js-parse-int 10))
                  rows (+ rows (if (and rowspan (not (zero? rowspan))) rowspan 1))
                  columns-in-row (reduce (fn [acc cell]
                                           (let [colspan (some-> (not-empty (dom/get-attr cell "colspan")) (js-parse-int 10))]
                                             (+ acc (if (and colspan (not (zero? colspan))) colspan 1))))
                                         0
                                         (dom/elements-by-tag tr "td"))]
              {:rows rows :columns (max columns columns-in-row)}))
          {:rows 0 :columns 0}
          (dom/elements-by-tag table "tr")))

(defn- mark-data-tables!
  "Look for 'data' (as opposed to 'layout') tables, for which we use similar checks as
   https://searchfox.org/mozilla-central/rev/f82d5c549f046cb64ce5602bfd894b7ae807c8f8/accessible/generic/TableAccessible.cpp#19"
  [root]
  (doseq [table (dom/elements-by-tag root "table")]
    (let [set-data-table! #(.put (dom/props table) "dataTable" (boolean %))
          caption (dom/first-by-tag table "caption")]
      (cond
        (= "presentation" (dom/get-attr table "role")) (set-data-table! false)
        (= "0" (dom/get-attr table "datatable")) (set-data-table! false)
        (not-empty (dom/get-attr table "summary")) (set-data-table! true)
        (and caption (pos? (dom/child-count caption))) (set-data-table! true)
        ;; If the table has a descendant with any of these tags, consider a data table:
        (some #(dom/first-by-tag table %) ["col" "colgroup" "tfoot" "thead" "th"]) (set-data-table! true)
        ;; Nested tables indicate a layout table:
        (dom/first-by-tag table "table") (set-data-table! false)
        :else
        (let [{:keys [rows columns]} (get-row-and-column-count table)]
          (if (or (>= rows 10) (> columns 4))
            (set-data-table! true)
            ;; Now just go by size entirely:
            (set-data-table! (> (* rows columns) 10))))))))

(defn- data-table? [t]
  (boolean (.get (dom/props t) "dataTable")))

(def ^:private image-ext-re (re "\\.(jpg|jpeg|png|webp)" i))

(defn- fix-lazy-images!
  "convert images and figures that have properties like data-src into images that can be
   loaded without JS"
  [ctx root]
  (doseq [elem (dom/elements-by-tag root ["img" "picture" "figure"])]
    (let [img? (and (= dom/html-ns (dom/namespace-uri elem)) (= "img" (dom/local-name elem)))
          src #(when img? (img-src ctx elem))
          srcset #(when img? (or (dom/get-attr elem "srcset") ""))
          b64-parts (when (not-empty (src))
                      (re-find (regexp :b64DataUrl) (src)))]
      ;; Make sure it's not SVG, because SVG can have a meaningful image in under 133 bytes.
      (when-not (and b64-parts (= "image/svg+xml" (second b64-parts)))
        ;; In some sites (e.g. Kotaku), they put 1px square image as base64 data uri in the src
        ;; attribute. So, here we check if the data uri is too short, just might as well remove it.
        (when b64-parts
          ;; Make sure this element has other attributes which contains image.
          ;; If it doesn't, then this src is important and shouldn't be removed.
          (let [src-could-be-removed (some (fn [[k v]]
                                             (and (not= k "src") (test? image-ext-re v)))
                                           (dom/attributes elem))]
            ;; Here we assume if image is less than 100 bytes (or 133B after encoded to base64)
            ;; it will be too small, therefore it might be placeholder image.
            (when src-could-be-removed
              (let [^String s (src)
                    m (re-matcher (re "base64\\s*" i) s)
                    b64-starts (+ (if (.find m) (.start m) -1) 7)
                    b64-length (- (count s) b64-starts)]
                (when (< b64-length 133)
                  (dom/remove-attr! elem "src"))))))
        ;; also check for "null" to work around https://github.com/jsdom/jsdom/issues/2580
        (when-not (and (or (not-empty (src))
                           (and (not-empty (srcset)) (not= (srcset) "null")))
                       (not (str/includes? (str/lower-case (str (class-name elem))) "lazy")))
          (loop [j 0]
            (when (< j (count (dom/attributes elem)))
              (let [[k v] (nth (dom/attributes elem) j)]
                (when-not (#{"src" "srcset" "alt"} k)
                  (let [copy-to (cond
                                  (test? (re "\\.(jpg|jpeg|png|webp)\\s+\\d") v) "srcset"
                                  (test? (re "^\\s*\\S+\\.(jpg|jpeg|png|webp)\\S*\\s*\\z") v) "src")]
                    (when copy-to
                      (cond
                        ;; if this is an img or picture, set the attribute directly
                        (#{"IMG" "PICTURE"} (tag-name elem))
                        (dom/set-attr! elem copy-to v)

                        ;; if the item is a <figure> that does not contain an image or picture,
                        ;; create one and place it inside the figure
                        (and (= "FIGURE" (tag-name elem))
                             (empty? (dom/elements-by-tag elem ["img" "picture"])))
                        (let [img (dom/create-element "img")]
                          (dom/set-attr! img copy-to v)
                          (dom/append-child! elem img))))))
                (recur (inc j))))))))))

(defn- get-text-density [e tags]
  (let [text-length (count (get-inner-text e true))]
    (if (= text-length 0)
      0.0
      (/ (double (reduce + 0 (map #(count (get-inner-text % true)) (dom/elements-by-tag e tags))))
         (double text-length)))))

(defn- get-char-count [e s]
  (dec (count (js-split (get-inner-text e) s))))

(defn- video-attr? [ctx el]
  (some (fn [[_ v]] (test? (:allowed-video-regex ctx) v)) (dom/attributes el)))

(defn- clean-conditionally!
  "Clean an element of all tags of type \"tag\" if they look fishy. \"Fishy\" is an
   algorithm based on content length, classnames, link density, number of images & embeds,
   etc."
  [ctx e tag]
  (when (flag-active? ctx FLAG_CLEAN_CONDITIONALLY)
    ;; Gather counts for other typical elements embedded within. Traverse backwards so we can
    ;; remove nodes at the same time without effecting the traversal.
    (remove-nodes!
     (dom/elements-by-tag e tag)
     (fn [node]
       (let [is-list (or (= tag "ul") (= tag "ol")
                         (let [list-length (reduce + 0 (map #(count (get-inner-text %))
                                                            (dom/elements-by-tag node ["ul" "ol"])))]
                           (> (/ (double list-length) (double (count (get-inner-text node)))) 0.9)))]
         (cond
           ;; First check if this node IS data table, in which case don't remove it.
           (and (= tag "table") (data-table? node)) false
           ;; Next check if we're inside a data table, in which case don't remove it as well.
           (has-ancestor-tag? node "table" -1 data-table?) false
           (has-ancestor-tag? node "code") false
           :else
           (let [weight (get-class-weight ctx node)]
             (cond
               (< weight 0) true
               (< (get-char-count node ",") 10)
               ;; If there are not very many commas, and the number of non-paragraph elements
               ;; is more than paragraphs or other ominous signs, remove the element.
               (let [p (count (dom/elements-by-tag node "p"))
                     img (count (dom/elements-by-tag node "img"))
                     li (- (count (dom/elements-by-tag node "li")) 100)
                     input (count (dom/elements-by-tag node "input"))
                     heading-density (get-text-density node ["h1" "h2" "h3" "h4" "h5" "h6"])
                     embeds (dom/elements-by-tag node ["object" "embed" "iframe"])
                     ;; If this embed has attribute that matches video regex, don't delete it.
                     ;; (For embed with <object> tag, Readability checks inner HTML as well, but
                     ;; it compares tagName to "object", which never matches.)
                     keep-video (some #(video-attr? ctx %) embeds)]
                 (if keep-video
                   false
                   (let [embed-count (count embeds)
                         link-density (get-link-density node)
                         content-length (count (get-inner-text node))
                         have-to-remove
                         (or (and (> img 1) (< (/ (double p) img) 0.5) (not (has-ancestor-tag? node "figure")))
                             (and (not is-list) (> li p))
                             (> input (Math/floor (/ (double p) 3)))
                             (and (not is-list) (< heading-density 0.9) (< content-length 25)
                                  (or (= img 0) (> img 2)) (not (has-ancestor-tag? node "figure")))
                             (and (not is-list) (< weight 25) (> link-density 0.2))
                             (and (>= weight 25) (> link-density 0.5))
                             (or (and (= embed-count 1) (< content-length 75)) (> embed-count 1)))]
                     ;; Allow simple lists of images to remain in pages
                     (if (and is-list have-to-remove)
                       (cond
                         ;; Don't filter in lists with li's that contain more than one child
                         (some #(> (dom/element-child-count %) 1) (dom/children node)) have-to-remove
                         ;; Only allow the list to remain if every li contains an image
                         (= img (count (dom/elements-by-tag node "li"))) false
                         :else have-to-remove)
                       have-to-remove))))
               :else false))))))))

(defn- clean!
  "Clean a node of all elements of type \"tag\". (Unless it's a youtube/vimeo video. People
   love movies.)"
  [ctx e tag]
  (let [is-embed (#{"object" "embed" "iframe"} tag)]
    (remove-nodes! (dom/elements-by-tag e tag)
                   (fn [element]
                     ;; Allow youtube and vimeo videos through as people usually want to see those.
                     ;; (Readability also checks an <object>'s inner HTML, but it compares
                     ;; tagName to "object", which never matches.)
                     (not (and is-embed (video-attr? ctx element)))))))

(defn- clean-matched-nodes!
  "Clean out elements that match the specified conditions"
  [e filter-fn]
  (let [end-of-search-marker-node (get-next-node e true)]
    (loop [next* (get-next-node e false)]
      (when (and next* (not (identical? next* end-of-search-marker-node)))
        (if (filter-fn next* (str (class-name-str next*) " " (id next*)))
          (recur (remove-and-get-next next*))
          (recur (get-next-node next* false)))))))

(defn- clean-headers!
  "Clean out spurious headers from an Element."
  [ctx e]
  (remove-nodes! (dom/elements-by-tag e ["h1" "h2"])
                 #(< (get-class-weight ctx %) 0)))

(defn- prep-article!
  "Prepare the article node for display. Clean out any inline styles, iframes, forms, strip
   extraneous <p> tags, etc."
  [ctx article-content]
  (clean-styles! article-content)

  ;; Check for data tables before we continue, to avoid removing items in those tables,
  ;; which will often be isolated even though they're visually linked to other content-ful
  ;; elements (text, images, etc.).
  (mark-data-tables! article-content)

  (fix-lazy-images! ctx article-content)

  ;; Clean out junk from the article content
  (clean-conditionally! ctx article-content "form")
  (clean-conditionally! ctx article-content "fieldset")
  (clean! ctx article-content "object")
  (clean! ctx article-content "embed")
  (clean! ctx article-content "footer")
  (clean! ctx article-content "link")
  (clean! ctx article-content "aside")

  ;; Clean out elements with little content that have "share" in their id/class
  ;; combinations from final top candidates, which means we don't remove the top
  ;; candidates even they have "share".
  (doseq [top-candidate (dom/children article-content)]
    (clean-matched-nodes! top-candidate
                          (fn [node match-string]
                            (and (test? (regexp :shareElements) match-string)
                                 (< (count (text-content node)) DEFAULT_CHAR_THRESHOLD)))))

  (clean! ctx article-content "iframe")
  (clean! ctx article-content "input")
  (clean! ctx article-content "textarea")
  (clean! ctx article-content "select")
  (clean! ctx article-content "button")
  (clean-headers! ctx article-content)

  ;; Do these last as the previous stuff may have removed junk that will affect these
  (clean-conditionally! ctx article-content "table")
  (clean-conditionally! ctx article-content "ul")
  (clean-conditionally! ctx article-content "div")

  ;; replace H1 with H2 as H1 should be only title that is displayed separately
  (replace-node-tags! (dom/elements-by-tag article-content "h1") "h2")

  ;; Remove extra paragraphs
  (remove-nodes! (dom/elements-by-tag article-content "p")
                 (fn [paragraph]
                   (let [total-count (count (dom/elements-by-tag paragraph ["img" "embed" "object" "iframe"]))]
                     (and (= total-count 0)
                          (= "" (get-inner-text paragraph false))))))

  (doseq [br (dom/elements-by-tag article-content "br")]
    (let [next* (next-node (dom/next-sibling br))]
      (when (and next* (= "P" (tag-name next*)))
        (dom/remove! br))))

  ;; Remove single-cell tables
  (doseq [table (dom/elements-by-tag article-content "table")]
    (let [tbody (if (has-single-tag-inside-element? table "TBODY")
                  (dom/first-element-child table)
                  table)]
      (when (has-single-tag-inside-element? tbody "TR")
        (let [row (dom/first-element-child tbody)]
          (when (has-single-tag-inside-element? row "TD")
            (let [cell (dom/first-element-child row)
                  cell (set-node-tag! cell (if (every? is-phrasing-content? (vec (dom/child-nodes cell)))
                                             "P"
                                             "DIV"))]
              (dom/replace-child! (dom/parent table) cell table))))))))

(defn- js-type-error [msg]
  (ex-info msg {:type ::type-error}))

(defn- parent-or-throw [node]
  (or (dom/parent node)
      (throw (js-type-error "Cannot read properties of null (reading 'tagName')"))))

(defn- grab-article
  "Using a variety of metrics (content score, classname, element types), find the content
   that is most likely to be the stuff a user wants to read. Then return it wrapped up in a
   div."
  [{:keys [doc] :as ctx}]
  (let [page (dom/body doc)]
    ;; We can't grab an article if we don't have a page!
    (when page
      (let [page-cache-html (dom/inner-html page)]
        (loop []
          (let [strip-unlikely-candidates (flag-active? ctx FLAG_STRIP_UNLIKELYS)
                ;; First, node prepping. Trash nodes that look cruddy (like ones with the
                ;; class name "comment", etc), and turn divs into P tags where they have been
                ;; used inappropriately (as in, where they contain no other block level
                ;; elements.)
                elements-to-score
                (loop [node (dom/document-element doc)
                       elements-to-score []
                       should-remove-title-header true]
                  (if-not node
                    elements-to-score
                    (let [_ (when (= "HTML" (tag-name node))
                              (vreset! (:article-lang ctx) (dom/get-attr node "lang")))
                          match-string (str (class-name-str node) " " (id node))]
                      (cond
                        (not (is-probably-visible? node))
                        (recur (remove-and-get-next node) elements-to-score should-remove-title-header)

                        ;; User is not able to see elements applied with both "aria-modal = true"
                        ;; and "role = dialog"
                        (and (= "true" (dom/get-attr node "aria-modal"))
                             (= "dialog" (dom/get-attr node "role")))
                        (recur (remove-and-get-next node) elements-to-score should-remove-title-header)

                        ;; Check to see if this node is a byline, and remove it if it is.
                        (check-byline! ctx node match-string)
                        (recur (remove-and-get-next node) elements-to-score should-remove-title-header)

                        (and should-remove-title-header (header-duplicates-title? ctx node))
                        (recur (remove-and-get-next node) elements-to-score false)

                        ;; Remove unlikely candidates
                        (and strip-unlikely-candidates
                             (test? (regexp :unlikelyCandidates) match-string)
                             (not (test? (regexp :okMaybeItsACandidate) match-string))
                             (not (has-ancestor-tag? node "table"))
                             (not (has-ancestor-tag? node "code"))
                             (not= "BODY" (tag-name node))
                             (not= "A" (tag-name node)))
                        (recur (remove-and-get-next node) elements-to-score should-remove-title-header)

                        (and strip-unlikely-candidates
                             (contains? UNLIKELY_ROLES (dom/get-attr node "role")))
                        (recur (remove-and-get-next node) elements-to-score should-remove-title-header)

                        ;; Remove DIV, SECTION, and HEADER nodes without any content(e.g. text,
                        ;; image, video, or iframe).
                        (and (#{"DIV" "SECTION" "HEADER" "H1" "H2" "H3" "H4" "H5" "H6"} (tag-name node))
                             (is-element-without-content? node))
                        (recur (remove-and-get-next node) elements-to-score should-remove-title-header)

                        :else
                        (let [elements-to-score (cond-> elements-to-score
                                                  (contains? DEFAULT_TAGS_TO_SCORE (tag-name node))
                                                  (conj node))
                              [node elements-to-score]
                              ;; Turn all divs that don't have children block level elements into p's
                              (if (= "DIV" (tag-name node))
                                (do
                                  ;; Put phrasing content into paragraphs.
                                  (loop [child-node (dom/first-child node)
                                         p nil]
                                    (when child-node
                                      (let [next-sibling (dom/next-sibling child-node)]
                                        (cond
                                          (is-phrasing-content? child-node)
                                          (cond
                                            (some? p) (do (dom/append-child! p child-node)
                                                          (recur next-sibling p))
                                            (not (is-whitespace? child-node))
                                            (let [p (dom/create-element "p")]
                                              (dom/replace-child! node p child-node)
                                              (dom/append-child! p child-node)
                                              (recur next-sibling p))
                                            :else (recur next-sibling p))

                                          (some? p)
                                          (do (while (and (dom/last-child p) (is-whitespace? (dom/last-child p)))
                                                (dom/remove! (dom/last-child p)))
                                              (recur next-sibling nil))

                                          :else (recur next-sibling p)))))
                                  ;; Sites like http://mobile.slate.com encloses each paragraph with
                                  ;; a DIV element. DIVs with only a P element inside and no text
                                  ;; content can be safely converted into plain P elements to avoid
                                  ;; confusing the scoring algorithm with DIVs with are, in practice,
                                  ;; paragraphs.
                                  (cond
                                    (and (has-single-tag-inside-element? node "P")
                                         (< (get-link-density node) 0.25))
                                    (let [new-node (first (dom/children node))]
                                      (dom/replace-child! (dom/parent node) new-node node)
                                      [new-node (conj elements-to-score new-node)])

                                    (not (has-child-block-element? node))
                                    (let [new-node (set-node-tag! node "P")]
                                      [new-node (conj elements-to-score new-node)])

                                    :else [node elements-to-score]))
                                [node elements-to-score])]
                          (recur (get-next-node node false) elements-to-score should-remove-title-header))))))

                ;; Loop through all paragraphs, and assign a score to them based on how
                ;; content-y they look. Then add their score to their parent node.
                ;;
                ;; A score is determined by things like number of commas, class names, etc.
                ;; Maybe eventually link density.
                candidates
                (reduce
                 (fn [candidates element-to-score]
                   (let [parent* (dom/parent element-to-score)]
                     (if (or (nil? parent*) (not (dom/element? parent*)))
                       candidates
                       ;; If this paragraph is less than 25 characters, don't even count it.
                       (let [inner-text (get-inner-text element-to-score)]
                         (if (< (count inner-text) 25)
                           candidates
                           ;; Exclude nodes with no ancestor.
                           (let [ancestors (get-node-ancestors element-to-score 5)]
                             (if (empty? ancestors)
                               candidates
                               (let [para-score (+ 1.0
                                                      ;; Add points for any commas within this paragraph.
                                                      (count (js-split inner-text ","))
                                                      ;; For every 100 characters in this paragraph, add
                                                      ;; another point. Up to 3 points.
                                                      (min (Math/floor (/ (count inner-text) 100.0)) 3.0))]
                                 ;; Initialize and score ancestors.
                                 (reduce
                                  (fn [candidates [level ancestor]]
                                    (let [ancestor-parent (dom/parent ancestor)]
                                      (if (or (not (dom/element? ancestor))
                                              (nil? ancestor-parent)
                                              (not (dom/element? ancestor-parent)))
                                        candidates
                                        (let [candidates (if (nil? (readability-data ancestor))
                                                           (do (initialize-node! ctx ancestor)
                                                               (conj candidates ancestor))
                                                           candidates)
                                              ;; Node score divider:
                                              ;; - parent:             1 (no division)
                                              ;; - grandparent:        2
                                              ;; - great grandparent+: ancestor level * 3
                                              score-divider (case (int level)
                                                              0 1.0
                                                              1 2.0
                                                              (* level 3.0))]
                                          (set-content-score! ancestor (+ (content-score ancestor)
                                                                          (/ para-score score-divider)))
                                          candidates))))
                                  candidates
                                  (map-indexed vector ancestors))))))))))
                 []
                 elements-to-score)

                ;; After we've calculated scores, loop through all of the possible candidate
                ;; nodes we found and find the one with the highest score.
                top-candidates
                (reduce
                 (fn [top-candidates candidate]
                   ;; Scale the final candidates score based on link density. Good content
                   ;; should have a relatively small link density (5% or less) and be mostly
                   ;; unaffected by this operation.
                   (let [candidate-score (* (content-score candidate) (- 1 (get-link-density candidate)))]
                     (set-content-score! candidate candidate-score)
                     (loop [t 0]
                       (if (< t (:nb-top-candidates ctx))
                         (let [a-top-candidate (get top-candidates t)]
                           (if (or (nil? a-top-candidate)
                                   (> candidate-score (content-score a-top-candidate)))
                             (let [v (vec (concat (subvec top-candidates 0 t) [candidate] (subvec top-candidates t)))]
                               (if (> (count v) (:nb-top-candidates ctx)) (pop v) v))
                             (recur (inc t))))
                         top-candidates))))
                 []
                 candidates)

                top-candidate (first top-candidates)

                [top-candidate needed-to-create-top-candidate]
                ;; If we still have no top candidate, just use the body as a last resort. We
                ;; also have to copy the body node so it is something we can modify.
                (if (or (nil? top-candidate) (= "BODY" (tag-name top-candidate)))
                  ;; Move all of the page's children into topCandidate
                  (let [top-candidate (dom/create-element "DIV")]
                    ;; Move everything (not just elements, also text nodes etc.) into the
                    ;; container so we even include text directly in the body:
                    (doseq [c (vec (dom/child-nodes page))]
                      (dom/append-child! top-candidate c))
                    (dom/append-child! page top-candidate)
                    (initialize-node! ctx top-candidate)
                    [top-candidate true])
                  ;; Find a better top candidate node if it contains (at least three) nodes
                  ;; which belong to `topCandidates` array and whose scores are quite closed
                  ;; with current `topCandidate` node.
                  (let [alternative-candidate-ancestors
                        (vec (for [c (rest top-candidates)
                                   :when (>= (/ (content-score c) (content-score top-candidate)) 0.75)]
                               (get-node-ancestors c)))
                        MINIMUM_TOPCANDIDATES 3
                        top-candidate
                        (if (>= (count alternative-candidate-ancestors) MINIMUM_TOPCANDIDATES)
                          (loop [parent-of-top-candidate (dom/parent top-candidate)]
                            (if (= "BODY" (tag-name parent-of-top-candidate))
                              top-candidate
                              (let [lists-containing-this-ancestor
                                    (loop [ancestor-index 0 n 0]
                                      (if (and (< ancestor-index (count alternative-candidate-ancestors))
                                               (< n MINIMUM_TOPCANDIDATES))
                                        (recur (inc ancestor-index)
                                               (if (some #(identical? % parent-of-top-candidate)
                                                         (nth alternative-candidate-ancestors ancestor-index))
                                                 (inc n)
                                                 n))
                                        n))]
                                (if (>= lists-containing-this-ancestor MINIMUM_TOPCANDIDATES)
                                  parent-of-top-candidate
                                  (recur (parent-or-throw parent-of-top-candidate))))))
                          top-candidate)
                        _ (when-not (readability-data top-candidate)
                            (initialize-node! ctx top-candidate))
                        ;; Because of our bonus system, parents of candidates might have scores
                        ;; themselves. They get half of the node. There won't be nodes with
                        ;; higher scores than our topCandidate, but if we see the score going
                        ;; *up* in the first few steps up the tree, that's a decent sign that
                        ;; there might be more content lurking in other places that we want to
                        ;; unify in. The sibling stuff below does some of that - but only if
                        ;; we've looked high enough up the DOM tree.
                        last-score (content-score top-candidate)
                        ;; The scores shouldn't get too low.
                        score-threshold (/ last-score 3)
                        top-candidate
                        (loop [parent-of-top-candidate (dom/parent top-candidate)
                               last-score last-score]
                          (cond
                            (= "BODY" (tag-name parent-of-top-candidate)) top-candidate
                            (nil? (readability-data parent-of-top-candidate))
                            (recur (parent-or-throw parent-of-top-candidate) last-score)
                            :else
                            (let [parent-score (content-score parent-of-top-candidate)]
                              (cond
                                (< parent-score score-threshold) top-candidate
                                ;; Alright! We found a better parent to use.
                                (> parent-score last-score) parent-of-top-candidate
                                :else (recur (parent-or-throw parent-of-top-candidate)
                                             (content-score parent-of-top-candidate))))))
                        ;; If the top candidate is the only child, use parent instead. This will
                        ;; help sibling joining logic when adjacent content is actually located
                        ;; in parent's sibling node.
                        top-candidate
                        (loop [top-candidate top-candidate]
                          (let [parent-of-top-candidate (dom/parent top-candidate)]
                            (if (and (not= "BODY" (tag-name parent-of-top-candidate))
                                     (= 1 (dom/element-child-count parent-of-top-candidate)))
                              (recur parent-of-top-candidate)
                              top-candidate)))]
                    (when-not (readability-data top-candidate)
                      (initialize-node! ctx top-candidate))
                    [top-candidate false]))

                ;; Now that we have the top candidate, look through its siblings for content
                ;; that might also be related. Things like preambles, content split by ads
                ;; that we removed, etc.
                article-content (dom/create-element "DIV")
                sibling-score-threshold (max 10.0 (* (content-score top-candidate) 0.2))
                ;; Keep potential top candidate's parent node to try to get text direction of
                ;; it later.
                parent-of-top-candidate (dom/parent top-candidate)
                _ (loop [s 0
                         sl (dom/element-child-count parent-of-top-candidate)]
                    (when (< s sl)
                      (let [sibling (nth (dom/children parent-of-top-candidate) s)
                            append
                            (if (identical? sibling top-candidate)
                              true
                              (let [top-class (class-name top-candidate)
                                    ;; Give a bonus if sibling nodes and top candidates have the
                                    ;; example same classname
                                    content-bonus (if (and (= (class-name sibling) top-class)
                                                           (not= top-class svg-class-name)
                                                           (not= top-class ""))
                                                    (* (content-score top-candidate) 0.2)
                                                    0.0)]
                                (cond
                                  (and (readability-data sibling)
                                       (>= (+ (content-score sibling) content-bonus) sibling-score-threshold))
                                  true

                                  (= "P" (dom/node-name sibling))
                                  (let [link-density (get-link-density sibling)
                                        node-content (get-inner-text sibling)
                                        node-length (count node-content)]
                                    (cond
                                      (and (> node-length 80) (< link-density 0.25)) true
                                      (and (< node-length 80) (> node-length 0) (= link-density 0.0)
                                           (test? (re "\\.( |\\z)") node-content))
                                      true
                                      :else false))

                                  :else false)))]
                        (if append
                          (let [sibling (if-not (contains? ALTER_TO_DIV_EXCEPTIONS (dom/node-name sibling))
                                          ;; We have a node that isn't a common block level element,
                                          ;; like a form or td tag. Turn it into a div so it doesn't get
                                          ;; filtered out later by accident.
                                          (set-node-tag! sibling "DIV")
                                          sibling)]
                            (dom/append-child! article-content sibling)
                            ;; sibling is removed from the parent's children when we call
                            ;; appendChild(). As a result, we must revisit this index since the
                            ;; nodes have been shifted.
                            (recur s (dec sl)))
                          (recur (inc s) sl)))))

                ;; So we have all of the content that we need. Now we clean it up for presentation.
                _ (prep-article! ctx article-content)

                _ (if needed-to-create-top-candidate
                    ;; We already created a fake div thing, and there wouldn't have been any
                    ;; siblings left for the previous loop, so there's no point trying to create
                    ;; a new div, and then move all the children over. Just assign IDs and class
                    ;; names here. No need to append because that already happened anyway.
                    (do (dom/set-attr! top-candidate "id" "readability-page-1")
                        (dom/set-attr! top-candidate "class" "page"))
                    (let [div (dom/create-element "DIV")]
                      (dom/set-attr! div "id" "readability-page-1")
                      (dom/set-attr! div "class" "page")
                      (doseq [c (vec (dom/child-nodes article-content))]
                        (dom/append-child! div c))
                      (dom/append-child! article-content div)))

                ;; Now that we've gone through the full algorithm, check to see if we got any
                ;; meaningful content. If we didn't, we may need to re-run grabArticle with
                ;; different flags set. This gives us a higher likelihood of finding the
                ;; content, and the sieve approach gives us a higher likelihood of finding the
                ;; -right- content.
                text-length (count (get-inner-text article-content true))
                [article-content parse-successful]
                (if (< text-length (:char-threshold ctx))
                  (do
                    (dom/set-inner-html! page page-cache-html (dom/owner-quirks? page))
                    (vswap! (:attempts ctx) conj {:article-content article-content :text-length text-length})
                    (cond
                      (flag-active? ctx FLAG_STRIP_UNLIKELYS)
                      (do (remove-flag! ctx FLAG_STRIP_UNLIKELYS) [article-content false])
                      (flag-active? ctx FLAG_WEIGHT_CLASSES)
                      (do (remove-flag! ctx FLAG_WEIGHT_CLASSES) [article-content false])
                      (flag-active? ctx FLAG_CLEAN_CONDITIONALLY)
                      (do (remove-flag! ctx FLAG_CLEAN_CONDITIONALLY) [article-content false])
                      :else
                      ;; No luck after removing flags, just return the longest text we found
                      ;; during the different loops
                      (let [best (first (sort-by (comp - :text-length) @(:attempts ctx)))]
                        ;; But first check if we actually have something
                        (if (zero? (:text-length best))
                          [nil ::give-up]
                          [(:article-content best) true]))))
                  [article-content true])]
            (cond
              (= parse-successful ::give-up) nil
              parse-successful
              (do
                ;; Find out text direction from ancestors of final top candidate.
                (some (fn [ancestor]
                        (when (dom/element? ancestor)
                          (when-some [article-dir (not-empty (dom/get-attr ancestor "dir"))]
                            (vreset! (:article-dir ctx) article-dir)
                            true)))
                      (concat [parent-of-top-candidate top-candidate]
                              (get-node-ancestors parent-of-top-candidate)))
                article-content)
              :else (recur))))))))

(defn- unescape-html-entities
  "Converts some of the common HTML entities in string to their corresponding characters."
  [s]
  (if (empty? s)
    s
    (-> s
        (replace-all #"&(quot|amp|apos|lt|gt);" (fn [^Matcher m] (HTML_ESCAPE_MAP (.group m 1))))
        (replace-all (re "&#(?:x([0-9a-z]{1,4})|([0-9]{1,4}));" i)
                     (fn [^Matcher m]
                       (let [hex (.group m 1)
                             num (if hex (js-parse-int hex 16) (js-parse-int (.group m 2) 10))]
                         (str (char (if num (bit-and (long num) 0xFFFF) 0)))))))))

(defn- parse-json-strict
  "JSON.parse: like cheshire, but fails if there's anything after the value."
  [^String s]
  (let [values (cheshire/parsed-seq (java.io.StringReader. s))
        v (first values)]
    (when (or (nil? (seq values)) (seq (rest values)))
      (throw (ex-info "Invalid JSON" {})))
    v))

(defn- get-json-ld
  "Try to extract metadata from JSON-LD object. For now, only Schema.org objects of type
   Article or its subtypes are supported."
  [ctx]
  (or
   (some
    (fn [json-ld-element]
      (when (= "application/ld+json" (dom/get-attr json-ld-element "type"))
        (try
          ;; Strip CDATA markers if present
          (let [content (str/replace (text-content json-ld-element)
                                     (re "^\\s*<!\\[CDATA\\[|\\]\\]>\\s*\\z")
                                     "")
                parsed (parse-json-strict content)
                js-string? string?
                ;; Like JS, property access on a non-object gives undefined, and calling
                ;; .match on a non-string throws a TypeError.
                prop (fn [obj k] (when (map? obj) (get obj k)))
                match (fn [s p]
                        (when-not (string? s) (throw (js-type-error "match is not a function")))
                        (test? p s))
                context (prop parsed "@context")]
            (when (and context (match context (re "^https?\\:\\/\\/schema\\.org\\z")))
              (let [parsed (if (and (not (prop parsed "@type")) (sequential? (prop parsed "@graph")))
                             ;; In JS, the find callback refers to this.REGEXPS, but `this` is
                             ;; the global object there, so it calls .match(undefined), which
                             ;; matches any string. So this finds the first item, or throws.
                             (some (fn [it]
                                     (when (nil? it)
                                       (throw (js-type-error "Cannot read properties of null")))
                                     (let [t (prop it "@type")]
                                       (when-not (js-falsy? t)
                                         (match t #""))
                                       it))
                                   (prop parsed "@graph"))
                             parsed)]
                (when (and parsed
                           (prop parsed "@type")
                           (match (prop parsed "@type") (regexp :jsonLdArticleTypes)))
                  (let [name* (prop parsed "name")
                        headline (prop parsed "headline")
                        author (prop parsed "author")
                        publisher (prop parsed "publisher")]
                    (cond-> {}
                      (and (js-string? name*) (js-string? headline) (not= name* headline))
                      ;; we have both name and headline element in the JSON-LD. They should
                      ;; both be the same but some websites like aktualne.cz put their own
                      ;; name into "name" and the article title to "headline" which confuses
                      ;; Readability. So we try to check if either "name" or "headline"
                      ;; closely matches the html title, and if so, use that one. If not,
                      ;; then we use "name" by default.
                      (assoc :title (let [title (get-article-title ctx)
                                          name-matches (> (text-similarity name* title) 0.75)
                                          headline-matches (> (text-similarity headline title) 0.75)]
                                      (if (and headline-matches (not name-matches))
                                        headline
                                        name*)))

                      (and (not (and (js-string? name*) (js-string? headline) (not= name* headline)))
                           (js-string? name*))
                      (assoc :title (trim name*))

                      (and (not (js-string? name*)) (js-string? headline))
                      (assoc :title (trim headline))

                      (and author (not (false? author)) (not= author "") (not= author 0)
                           (js-string? (prop author "name")))
                      (assoc :byline (trim (prop author "name")))

                      (and (sequential? author)
                           (map? (first author))
                           (js-string? (get (first author) "name")))
                      (assoc :byline (->> author
                                          (filter #(and (map? %) (string? (get % "name"))))
                                          (map #(trim (get % "name")))
                                          (str/join ", ")))

                      (js-string? (prop parsed "description"))
                      (assoc :excerpt (trim (prop parsed "description")))

                      (and publisher (js-string? (prop publisher "name")))
                      (assoc :siteName (trim (prop publisher "name")))))))))
          (catch Exception _
            nil))))
    (dom/elements-by-tag (:doc ctx) "script"))
   {}))

(defn- get-article-metadata
  "Attempts to get excerpt and byline metadata for the article."
  [{:keys [doc] :as ctx} json-ld]
  (let [;; property is a space-separated list of values
        property-pattern (re "\\s*(dc|dcterm|og|twitter)\\s*:\\s*(author|creator|description|title|site_name)\\s*" i)
        ;; name is a single value
        name-pattern (re "^\\s*(?:(dc|dcterm|og|twitter|weibo:(article|webpage))\\s*[\\.:]\\s*)?(author|creator|description|title|site_name)\\s*\\z" i)
        values
        (reduce
         (fn [values element]
           (let [element-name (dom/get-attr element "name")
                 element-property (dom/get-attr element "property")
                 content (dom/get-attr element "content")]
             (if (empty? content)
               values
               (let [match (when (not-empty element-property)
                             (let [m (re-matcher property-pattern element-property)]
                               (when (.find m) (.group m))))
                     values (if match
                              ;; Convert to lowercase, and remove any whitespace so we can
                              ;; match below.
                              (assoc values (str/replace (str/lower-case match) (re "\\s") "") (trim content))
                              values)]
                 (if (and (not match) (not-empty element-name) (test? name-pattern element-name))
                   ;; Convert to lowercase, remove any whitespace, and convert dots to
                   ;; colons so we can match below.
                   (assoc values
                          (-> (str/lower-case element-name)
                              (str/replace (re "\\s") "")
                              (str/replace "." ":"))
                          (trim content))
                   values)))))
         {}
         (dom/elements-by-tag doc "meta"))
        or* (fn [& xs] (some not-empty xs))
        title (or (or* (:title json-ld)
                       (values "dc:title")
                       (values "dcterm:title")
                       (values "og:title")
                       (values "weibo:article:title")
                       (values "weibo:webpage:title")
                       (values "title")
                       (values "twitter:title"))
                  (get-article-title ctx))
        byline (or* (:byline json-ld)
                    (values "dc:creator")
                    (values "dcterm:creator")
                    (values "author"))
        excerpt (or* (:excerpt json-ld)
                     (values "dc:description")
                     (values "dcterm:description")
                     (values "og:description")
                     (values "weibo:article:description")
                     (values "weibo:webpage:description")
                     (values "description")
                     (values "twitter:description"))
        site-name (or* (:siteName json-ld)
                       (values "og:site_name"))]
    ;; in many sites the meta value is escaped with HTML entities, so here we need to
    ;; unescape it
    {:title (unescape-html-entities title)
     :byline (unescape-html-entities byline)
     :excerpt (unescape-html-entities excerpt)
     :siteName (unescape-html-entities site-name)}))

(defn- is-single-image?
  "Check if node is image, or if node contains exactly only one image whether as a direct
   child or as its descendants."
  [node]
  (cond
    (= "IMG" (tag-name node)) true
    (or (not= 1 (dom/element-child-count node))
        (not= "" (trim (text-content node)))) false
    :else (recur (first (dom/children node)))))

(defn- unwrap-noscript-images!
  "Find all <noscript> that are located after <img> nodes, and which contain only one <img>
   element. Replace the first image with the image from inside the <noscript> tag, and
   remove the <noscript> tag. This improves the quality of the images we use on some sites
   (e.g. Medium)."
  [{:keys [doc]}]
  ;; Find img without source or attributes that might contains image, and remove it. This is
  ;; done to prevent a placeholder img is replaced by img from noscript in next step.
  (doseq [img (dom/elements-by-tag doc "img")]
    (when-not (some (fn [[k v]]
                      (or (#{"src" "srcset" "data-src" "data-srcset"} k)
                          (test? image-ext-re v)))
                    (dom/attributes img))
      (dom/remove-child! (dom/parent img) img)))

  ;; Next find noscript and try to extract its image
  (doseq [noscript (dom/elements-by-tag doc "noscript")]
    ;; Parse content of noscript and make sure it only contains image
    (let [tmp (dom/create-element "div")]
      (dom/set-inner-html! tmp (dom/inner-html noscript) (dom/owner-quirks? doc))
      (when (is-single-image? tmp)
        ;; If noscript has previous sibling and it only contains image, replace it with
        ;; noscript content. However we also keep old attributes that might contains image.
        (let [prev-element (dom/previous-element-sibling noscript)]
          (when (and prev-element (is-single-image? prev-element))
            (let [prev-img (if (= "IMG" (tag-name prev-element))
                             prev-element
                             (dom/first-by-tag prev-element "img"))
                  new-img (dom/first-by-tag tmp "img")]
              (doseq [[k v] (dom/attributes prev-img)
                      :when (not= v "")
                      :when (or (= k "src") (= k "srcset") (test? image-ext-re v))
                      :when (not= (dom/get-attr new-img k) v)]
                (dom/set-attr! new-img
                               (if (dom/has-attr? new-img k) (str "data-old-" k) k)
                               v))
              (dom/replace-child! (dom/parent noscript) (dom/first-element-child tmp) prev-element))))))))

(defn- remove-scripts!
  "Removes script tags from the document."
  [{:keys [doc]}]
  (remove-nodes! (dom/elements-by-tag doc ["script" "noscript"])))

(defn- post-process-content!
  "Run any post-process modifications to article content as necessary."
  [ctx article-content]
  ;; Readability cannot open relative uris so we convert them to absolute uris.
  (fix-relative-uris! ctx article-content)
  (simplify-nested-elements! article-content)
  (when-not (:keep-classes ctx)
    ;; Remove classes.
    (clean-classes! ctx article-content)))

(defn parse-document
  "Runs Readability on a com.yakread.lib.dom document, which it modifies. Takes the same
   options as parse."
  [doc {:keys [url max-elems-to-parse nb-top-candidates char-threshold classes-to-preserve
               keep-classes disable-json-ld allowed-video-regex]}]
  (let [ctx {:doc doc
             :document-uri (or (some-> url url/href) "about:blank")
             :max-elems-to-parse (or max-elems-to-parse DEFAULT_MAX_ELEMS_TO_PARSE)
             :nb-top-candidates (or nb-top-candidates DEFAULT_N_TOP_CANDIDATES)
             :char-threshold (or char-threshold DEFAULT_CHAR_THRESHOLD)
             :classes-to-preserve (concat CLASSES_TO_PRESERVE classes-to-preserve)
             :keep-classes (boolean keep-classes)
             :disable-json-ld (boolean disable-json-ld)
             :allowed-video-regex (or allowed-video-regex (regexp :videos))
             :flags (volatile! (bit-or FLAG_STRIP_UNLIKELYS FLAG_WEIGHT_CLASSES FLAG_CLEAN_CONDITIONALLY))
             :article-title (volatile! nil)
             :article-byline (volatile! nil)
             :article-dir (volatile! nil)
             :article-lang (volatile! ::undefined)
             :attempts (volatile! [])}]
    ;; Avoid parsing too large documents, as per configuration option
    (when (pos? (:max-elems-to-parse ctx))
      (let [num-tags (count (dom/descendant-elements doc))]
        (when (> num-tags (:max-elems-to-parse ctx))
          (throw (ex-info (str "Aborting parsing document; " num-tags " elements found")
                          {:num-tags num-tags})))))

    ;; Unwrap image from noscript
    (unwrap-noscript-images! ctx)

    ;; Extract JSON-LD metadata before removing scripts
    (let [json-ld (if (:disable-json-ld ctx) {} (get-json-ld ctx))]
      ;; Remove script tags from the document.
      (remove-scripts! ctx)
      (prep-document! ctx)
      (let [metadata (get-article-metadata ctx json-ld)]
        (vreset! (:article-title ctx) (:title metadata))
        (when-some [article-content (grab-article ctx)]
          (post-process-content! ctx article-content)
          ;; If we haven't found an excerpt in the article's metadata, use the article's
          ;; first paragraph as the excerpt. This is used for displaying a preview of the
          ;; article's content.
          (let [excerpt (or (not-empty (:excerpt metadata))
                            (some-> (dom/first-by-tag article-content "p") text-content trim)
                            (:excerpt metadata))
                text-content* (text-content article-content)
                lang @(:article-lang ctx)]
            (cond-> {:title @(:article-title ctx)
                     :byline (or (not-empty (:byline metadata)) @(:article-byline ctx))
                     :dir @(:article-dir ctx)
                     :content (dom/inner-html article-content)
                     :textContent text-content*
                     :length (count text-content*)
                     :siteName (or (not-empty (:siteName metadata)) nil)}
              (not= lang ::undefined) (assoc :lang lang)
              (some? excerpt) (assoc :excerpt excerpt))))))))

(defn parse
  "Runs Readability on an HTML string, like this in JS:

     new Readability(new JSDOM(html, {url}).window.document, options).parse()

   Returns nil if no article was found, or a map with the same keys as the JS result:
   :title :byline :dir :lang :content :textContent :length :excerpt :siteName. (Like the JS
   result serialized as JSON, :excerpt is left out when it's undefined.)

   Options:
     :url                  the document's URL, for resolving relative links
     :max-elems-to-parse   throw if the document has more elements than this
     :nb-top-candidates    default 5
     :char-threshold       default 500
     :classes-to-preserve  classes to keep (besides \"page\")
     :keep-classes         keep all classes
     :disable-json-ld      don't read metadata from JSON-LD
     :allowed-video-regex  a regex for iframe/embed/object URLs to keep"
  [html opts]
  (parse-document (dom/parse html) opts))
