(ns com.yakread.lib.readability-test
  "Tests for the Clojure port of @mozilla/readability 0.4.4.

   1. Upstream's test pages (test/fixtures/readability, from mozilla/readability at 0.4.4),
      checked the way upstream checks them.
   2. Upstream's API tests.
   3. Comparisons against the JS library (via com.yakread.lib.js-reference), on the test
      pages and on generated documents. These need `npm ci` in test/js-reference."
  (:require
   [cheshire.core :as cheshire]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check :as tc]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [com.yakread.lib.dom :as dom]
   [com.yakread.lib.js-reference :as js]
   [com.yakread.lib.readability :as readability]))

(def test-pages-dir "test/fixtures/readability")

(def fake-url "http://fakehost/test/page.html")

(defn test-pages []
  (->> (.listFiles (io/file test-pages-dir))
       (filter #(.isDirectory %))
       (map #(.getName %))
       sort))

(defn read-page [page-name]
  (let [f #(str/trim (slurp (io/file test-pages-dir page-name %)))]
    {:source (f "source.html")
     :expected-content (f "expected.html")
     :expected-metadata (cheshire/parse-string (f "expected-metadata.json"))}))

;; ---------------------------------------------------------------------------
;; DOM comparison, like upstream's test-readability.js

(defn- remove-comments! [node]
  (doseq [c (vec (dom/child-nodes node))]
    (case (int (dom/node-type c))
      8 (dom/remove! c)
      1 (remove-comments! c)
      nil)))

(defn- in-order-traverse [node]
  (if-some [c (dom/first-child node)]
    c
    (loop [node node]
      (cond
        (nil? node) nil
        (dom/next-sibling node) (dom/next-sibling node)
        :else (recur (dom/parent node))))))

(defn- in-order-ignore-empty-text [node]
  (loop [node (in-order-traverse node)]
    (if (and node (dom/text? node) (str/blank? (dom/data node)))
      (recur (in-order-traverse node))
      node)))

(defn- collapse-ws [s]
  ;; Upstream pretty-prints both sides before comparing, which changes whitespace at the
  ;; edges of text nodes. We compare without pretty-printing, so we also trim.
  (str/trim (str/replace s #"\s+" " ")))

(defn- node-str [n]
  (cond
    (nil? n) "(no node)"
    (dom/text? n) (str "#text(" (collapse-ws (dom/data n)) ")")
    (not (dom/element? n)) (str "node type " (dom/node-type n))
    :else (str (dom/local-name n)
               (when-some [id (not-empty (dom/get-attr n "id"))] (str "#" id))
               (when-some [c (not-empty (dom/get-attr n "class"))] (str ".(" c ")")))))

(defn dom-differences
  "Compares two HTML fragments like upstream's tests do. Returns nil if they match, or a
   description of the first difference."
  [actual-html expected-html]
  (let [doc-element #(dom/document-element (dom/parse %))]
    (loop [a (doc-element actual-html)
           e (doc-element expected-html)]
      (when (or a e)
        (let [diff (cond
                     (or (nil? a) (nil? e)) [(node-str a) (node-str e)]
                     (not= (node-str a) (node-str e)) [(node-str a) (node-str e)]
                     (and (dom/element? a)
                          (not= (sort (dom/attributes a)) (sort (dom/attributes e))))
                     [(node-str a) (dom/attributes a) (dom/attributes e)])]
          (if diff
            {:difference diff
             :context (some-> (or a e) dom/parent dom/outer-html (subs 0) (as-> s (subs s 0 (min 300 (count s)))))}
            (recur (in-order-ignore-empty-text a)
                   (in-order-ignore-empty-text e))))))))

;; ---------------------------------------------------------------------------
;; 1. Upstream test pages

(defn- parse-like-upstream [source]
  (let [doc (dom/parse source)]
    (remove-comments! doc)
    (readability/parse-document doc {:url fake-url
                                      :classes-to-preserve ["caption"]})))

(deftest test-pages-test
  (doseq [page-name (test-pages)
          :let [{:keys [source expected-content expected-metadata]} (read-page page-name)
                result (parse-like-upstream source)]]
    (testing page-name
      (is (some? result))
      (is (nil? (dom-differences (:content result) expected-content)))
      (is (= (get expected-metadata "title") (:title result)))
      (is (= (get expected-metadata "byline") (:byline result)))
      (is (= (get expected-metadata "excerpt") (:excerpt result)))
      (is (= (get expected-metadata "siteName") (:siteName result)))
      (when-some [dir (get expected-metadata "dir")]
        (is (= dir (:dir result))))
      (when-some [lang (get expected-metadata "lang")]
        (is (= lang (:lang result)))))))

;; ---------------------------------------------------------------------------
;; 2. Upstream API tests

(deftest api-test
  (testing "maxElemsToParse"
    ;; Upstream expects 2 here because its tests use JSDOMParser; jsdom (which yakread used)
    ;; also creates <head> and <body>, so it finds 4.
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Aborting parsing document; 4 elements found"
                          (readability/parse "<html><div>yo</div></html>"
                                             {:url fake-url :max-elems-to-parse 1}))))
  (testing "keepClasses"
    (let [html "<div class=\"page foo\"><p class=\"bar\">Lorem ipsum dolor sit amet, consectetur adipiscing elit, sed do eiusmod tempor.</p></div>"
          classes #(set (re-seq #"class=\"[^\"]*\"" (:content (readability/parse html (merge {:url fake-url :char-threshold 20} %)))))]
      (is (= #{"class=\"page\""} (classes {})))
      (is (contains? (classes {:keep-classes true}) "class=\"bar\""))))
  (testing "custom video regex"
    (is (= (str "<div id=\"readability-page-1\" class=\"page\">"
                "<p>Lorem ipsum dolor sit amet, consectetur adipiscing elit. Nunc mollis leo lacus, vitae semper nisl ullamcorper ut.</p>"
                "<iframe src=\"https://mycustomdomain.com/some-embeds\"></iframe>"
                "</div>")
           (:content (readability/parse
                      (str "<p>Lorem ipsum dolor sit amet, consectetur adipiscing elit. Nunc mollis leo lacus, vitae semper nisl ullamcorper ut.</p>"
                           "<iframe src=\"https://mycustomdomain.com/some-embeds\"></iframe>")
                      {:url fake-url
                       :char-threshold 20
                       :allowed-video-regex #".*mycustomdomain.com.*"})))))
  (testing "no body"
    (is (nil? (readability/parse "" {:url fake-url}))))
  (testing "result keys"
    (is (= #{:title :byline :dir :lang :content :textContent :length :excerpt :siteName}
           (set (keys (readability/parse "<p>hello</p>" {:url fake-url})))))))

;; ---------------------------------------------------------------------------
;; 3. Comparisons with the JS library

(defn- js-result [html url]
  (some-> (js/readability html url) (update-keys keyword)))

(defn- clj-result [html url]
  (readability/parse html {:url url}))

(defn- same-as-js? [html url]
  (= (js-result html url) (clj-result html url)))

(deftest test-pages-match-js-test
  (when (js/available?)
    (doseq [page-name (test-pages)
            :let [{:keys [source]} (read-page page-name)]]
      (testing page-name
        (is (= (js-result source fake-url)
               (clj-result source fake-url)))))))

;; Generated documents. These aim at the parts of the algorithm that decide what's kept:
;; class/id names that the scoring regexes look for, text lengths around thresholds, links,
;; lazy images, <br> chains, tables, hidden elements, metadata and JSON-LD.

(def ^:private gen-word
  (gen/elements ["lorem" "ipsum" "dolor" "sit" "amet," "consectetur" "adipiscing" "elit."
                 "sed" "do" "eiusmod" "tempor" "incididunt" "ut" "labore" "et" "dolore"
                 "magna" "aliqua." "Ut" "enim," "ad" "minim" "veniam," "quis" "nostrud"
                 "&amp;" "&nbsp;" "café" "naïve" "東京" "😀" "a<b" "x>y" "\"q\"" "it's"]))

(def ^:private gen-text
  (gen/fmap #(str/join " " %)
            (gen/one-of [(gen/vector gen-word 0 4)
                         (gen/vector gen-word 5 30)
                         (gen/vector gen-word 30 120)])))

(def ^:private gen-class-word
  (gen/elements ["article" "body" "content" "entry" "main" "page" "post" "text" "blog" "story"
                 "comment" "sidebar" "footer" "header" "menu" "related" "social" "sponsor"
                 "ad-break" "share" "sharedaddy" "byline" "author" "hidden" "caption" "lazy"
                 "nav" "promo" "widget" "meta" "media" "fallback-image" "foo" "bar" "-ad-"
                 "pagination" "disqus" "banner" "shadow" "column"]))

(def ^:private gen-class
  (gen/fmap #(str/join " " %) (gen/vector gen-class-word 1 3)))

(def ^:private gen-url
  (gen/elements ["/a/b.html" "c.html" "../up.html" "#frag" "#" "?q=1" "//other.example/x"
                 "https://example.com/path?x=1#y" "javascript:void(0)" "mailto:a@b.c"
                 "/img/pic.jpg" "pic.png" "http://fakehost/test/img.webp"
                 "data:image/png;base64,iVBORw0KGgo=" "a b.html" "/ü.html"
                 "https://www.youtube.com/embed/abc" "https://player.vimeo.com/video/1"
                 "" "  /spaced.jpg  "]))

(def ^:private gen-attr
  (gen/one-of
   [(gen/fmap (fn [c] ["class" c]) gen-class)
    (gen/fmap (fn [c] ["id" c]) gen-class-word)
    (gen/fmap (fn [u] ["href" u]) gen-url)
    (gen/fmap (fn [u] ["src" u]) gen-url)
    (gen/fmap (fn [u] ["data-src" u]) gen-url)
    (gen/fmap (fn [u] ["srcset" (str u " 1x, " u " 2x")]) gen-url)
    (gen/elements [["style" "display:none"] ["style" "display: block; color: red"]
                   ["style" "DISPLAY:NONE"] ["hidden" ""] ["aria-hidden" "true"]
                   ["aria-hidden" "false"] ["role" "navigation"] ["role" "dialog"]
                   ["aria-modal" "true"] ["role" "presentation"] ["rel" "author"]
                   ["itemprop" "author"] ["dir" "rtl"] ["lang" "fr"] ["align" "center"]
                   ["width" "100"] ["height" "50"] ["bgcolor" "red"] ["colspan" "2"]
                   ["rowspan" "3"] ["summary" "data"] ["datatable" "0"] ["title" "t"]])]))

(def ^:private block-tags
  ["div" "div" "div" "p" "p" "p" "section" "article" "aside" "header" "footer" "nav" "main"
   "h1" "h2" "h3" "ul" "ol" "li" "blockquote" "pre" "table" "tr" "td" "th" "form" "figure"
   "figcaption" "code" "dl" "dt" "dd" "center" "font"])

(def ^:private inline-tags
  ["span" "a" "a" "b" "i" "em" "strong" "img" "br" "br" "br" "small" "sup" "abbr" "time"
   "iframe" "object" "embed" "input" "button" "noscript" "picture" "source" "svg" "math"
   "del" "ins" "label" "textarea" "select" "video" "audio" "hr" "script" "style"])

(defn- render-element [[tag attrs children]]
  (str "<" tag
       (apply str (for [[k v] attrs] (str " " k "=\"" (str/replace v "\"" "&quot;") "\"")))
       ">"
       (apply str children)
       (when-not (dom/void-elements tag) (str "</" tag ">"))))

(def ^:private gen-node
  (gen/recursive-gen
   (fn [inner]
     (gen/fmap render-element
               (gen/tuple (gen/elements (concat block-tags inline-tags))
                          (gen/vector gen-attr 0 3)
                          (gen/vector inner 0 6))))
   (gen/one-of [gen-text
                gen-text
                (gen/fmap render-element
                          (gen/tuple (gen/elements inline-tags)
                                     (gen/vector gen-attr 0 3)
                                     (gen/vector gen-text 0 1)))
                (gen/return "<br><br>")
                (gen/return "<br> <br>")
                (gen/return "<!-- comment -->")])))

(def ^:private gen-title
  (gen/fmap (fn [[a sep b]] (str a sep b))
            (gen/tuple gen-text
                       (gen/elements [" | " " - " " » " ": " " / " "" " \\ "])
                       gen-text)))

(def ^:private gen-head
  (gen/fmap
   (fn [[title metas json-ld base]]
     (str "<head>"
          (when base (str "<base href=\"" base "\">"))
          (when title (str "<title>" title "</title>"))
          (apply str metas)
          json-ld
          "</head>"))
   (gen/tuple
    (gen/one-of [(gen/return nil) gen-title])
    (gen/vector
     (gen/fmap (fn [[attr name content]]
                 (str "<meta " attr "=\"" name "\" content=\"" content "\">"))
               (gen/tuple (gen/elements ["name" "property"])
                          (gen/elements ["og:title" "og:description" "og:site_name" "author"
                                         "description" "twitter:title" "dc:creator"
                                         "dc:title" "weibo:article:title" "title"
                                         "twitter:description" "og:author"])
                          (gen/one-of [gen-text (gen/return "A &amp; B &#39;c&#x27; &lt;")])))
     0 4)
    (gen/one-of
     [(gen/return nil)
      (gen/fmap (fn [[t name headline author]]
                  (str "<script type=\"application/ld+json\">"
                       (cheshire/generate-string
                        {"@context" "https://schema.org"
                         "@type" t
                         "name" name
                         "headline" headline
                         "author" author
                         "publisher" {"name" "Pub"}
                         "description" "Desc"})
                       "</script>"))
                (gen/tuple (gen/elements ["Article" "NewsArticle" "BlogPosting" "WebPage"])
                           gen-text
                           gen-text
                           (gen/elements [{"name" "Ann"} [{"name" "Ann"} {"name" "Bo"}] "Cy"])))])
    (gen/elements [nil nil nil "http://other.example/base/" "/root/"]))))

(def gen-document
  (gen/fmap (fn [[head body-attrs nodes]]
              (str "<!DOCTYPE html><html>" head
                   "<body" (apply str (for [[k v] body-attrs] (str " " k "=\"" v "\""))) ">"
                   (apply str nodes)
                   "</body></html>"))
            (gen/tuple gen-head
                       (gen/vector gen-attr 0 1)
                       (gen/vector gen-node 1 12))))

(deftest generated-documents-match-js-test
  (when (js/available?)
    (let [result (tc/quick-check 300
                                 (prop/for-all [html gen-document
                                                url (gen/elements [fake-url
                                                                   "https://example.com/a/b/c.html?x=1"])]
                                   (same-as-js? html url))
                                 :seed 42
                                 :max-size 40)]
      (is (:pass? result)
          (pr-str (select-keys result [:fail :shrunk :seed]))))))
