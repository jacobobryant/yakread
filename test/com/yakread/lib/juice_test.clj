(ns com.yakread.lib.juice-test
  "Tests for the Clojure port of juice 8.1.0.

   1. Upstream's test cases (test/fixtures/juice, from Automattic/juice at v8.1.0).
   2. Upstream's unit tests (test/juice.test.js and test/run.js).
   3. Comparisons against the JS library (via com.yakread.lib.js-reference), on the test
      cases and on generated documents. These need `npm ci` in test/js-reference."
  (:require
   [cheshire.core :as cheshire]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check :as tc]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [com.yakread.lib.js-reference :as js]
   [com.yakread.lib.juice :as juice]))

(def cases-dir "test/fixtures/juice")

(defn- normalize-line-endings [s]
  (-> s (str/replace "\r\n" "\n") (str/replace "\n" "\r\n")))

(defn- same-output? [actual expected]
  (= (normalize-line-endings (str/trim actual))
     (normalize-line-endings (str/trim expected))))

(defn- case-names [dir]
  (->> (.listFiles (io/file cases-dir dir))
       (map #(.getName %))
       (keep #(second (re-matches #"(.*)\.html" %)))
       sort))

(defn- read-case [path]
  (let [f #(let [file (io/file cases-dir (str path %))]
             (when (.exists file) (slurp file)))]
    {:html (f ".html")
     :css (f ".css")
     :config (some-> (f ".json") cheshire/parse-string)
     :expected (f ".out")}))

(defn- camel->kebab [k]
  (keyword (str/replace k #"[A-Z]" #(str "-" (str/lower-case %)))))

(defn config->opts
  "Converts a juice options object (as JSON) to options for com.yakread.lib.juice."
  [config]
  (into {}
        (map (fn [[k v]]
               [(camel->kebab k)
                (if (= k "codeBlocks")
                  (update-vals v #(update-keys % keyword))
                  v)]))
        config))

;; ---------------------------------------------------------------------------
;; 1. Upstream test cases

(deftest cases-test
  ;; Upstream runs these with juice.inlineContent(html, css, {}).
  (doseq [case-name (case-names "")
          :let [{:keys [html css expected]} (read-case case-name)]]
    (testing case-name
      (is (same-output? (juice/inline-content html css {}) expected)))))

(def ^:private resource-cases
  "juice-content cases that upstream runs with juice.juiceResources, which first inlines
   <link> stylesheets (and images and scripts) with web-resource-inliner. The port only
   has the synchronous juice() that yakread uses, which never fetches anything, so these
   cases don't apply. xml uses xmlMode, which the port doesn't support."
  #{"embed" "file-missing" "relative-url" "xml"})

(deftest juice-content-cases-test
  (doseq [case-name (case-names "juice-content")
          :when (not (resource-cases case-name))
          :let [{:keys [html config expected]} (read-case (str "juice-content/" case-name))]]
    (testing case-name
      (is (same-output? (juice/juice html (config->opts config)) expected)))))

(deftest code-blocks-test
  (let [{:keys [html css config expected]} (read-case "cli/code-block-cli")]
    (is (same-output? (juice/juice html (assoc (config->opts config) :extra-css css))
                      expected))))

;; ---------------------------------------------------------------------------
;; 2. Upstream unit tests

(defmacro ^:private are-equal [pairs]
  `(doseq [[expected# actual#] ~pairs]
     (is (= expected# actual#))))

(deftest extract-test
  (are-equal [[["#a"] (juice/extract "#a")]
              [["#a" ".b"] (juice/extract "#a, .b")]
              [["#a" ".b"] (juice/extract "#a, .b,")]
              [[".test.a" "#a.b"] (juice/extract ".test.a, #a.b")]
              [["a[type=text, a=b]" ".a" ".b" "#c #d"] (juice/extract "a[type=text, a=b], .a, .b, #c #d")]
              [["a:not(.a,.b,.c)"] (juice/extract "a:not(.a,.b,.c)")]
              [["a:not(.a,.b,.c)" ".b"] (juice/extract "a:not(.a,.b,.c), .b")]
              [["a:not(.a,.b,[type=text])" ".b"] (juice/extract "a:not(.a,.b,[type=text]), .b")]
              [["a:not(.a,.b,[type=text, a=b])" ".b"] (juice/extract "a:not(.a,.b,[type=text, a=b]), .b")]]))

(deftest specificity-comparison-test
  (are-equal [[[0 2 0 0] (juice/compare-specificity [0 1 2 3] [0 2 0 0])]
              [[0 2 0 0] (juice/compare-specificity [0 2 0 0] [0 1 2 3])]
              [[0 0 0 10] (juice/compare-specificity [0 0 0 4] [0 0 0 10])]
              [[0 0 0 10] (juice/compare-specificity [0 0 0 10] [0 0 0 4])]
              [[0 4 0 0] (juice/compare-specificity [0 4 0 0] [0 0 100 4])]
              [[0 4 0 0] (juice/compare-specificity [0 0 100 4] [0 4 0 0])]
              [[0 1 1 15] (juice/compare-specificity [0 1 1 5] [0 1 1 15])]
              [[0 1 1 15] (juice/compare-specificity [0 1 1 15] [0 1 1 5])]])
  (testing "the second argument wins a draw"
    (let [b [0 1 1 4]]
      (is (identical? b (juice/compare-specificity [0 1 1 4] b))))))

(deftest specificity-test
  (are-equal [[[0 1 0 0] (juice/specificity "#test")]
              [[0 3 0 0] (juice/specificity "#a #b #c")]
              [[0 0 3 0] (juice/specificity ".a .b .c")]
              [[0 0 3 3] (juice/specificity "div.a div.b div.c")]
              [[0 0 0 3] (juice/specificity "div a span")]
              [[0 1 1 1] (juice/specificity "#test input[type=text]")]
              [[0 0 1 0] (juice/specificity "[type=text]")]
              [[0 0 0 0] (juice/specificity "*")]
              [[0 0 0 1] (juice/specificity "div *")]
              [[0 0 2 1] (juice/specificity "div.a.b")]
              [[0 0 2 1] (juice/specificity "div:not(.a):not(.b)")]
              [[0 0 1 1] (juice/specificity "div.a")]
              [[0 0 1 1] (juice/specificity ".a:first-child")]
              [[0 0 1 1] (juice/specificity "div:not(.c)")]]))

(deftest property-comparison-test
  (let [prop (fn [k v sel] (juice/property k v (juice/selector sel)))]
    (let [a (prop "color" "white" "#woot")
          b (prop "color" "red" "#a #woot")]
      (is (identical? b (juice/compare-properties a b))))
    (let [a (prop "background-color" "red" "#a")
          b (prop "background-color" "red" ".a.b.c")]
      (is (identical? a (juice/compare-properties a b))))
    (let [a (prop "background-color" "red" "#a .b.c")
          b (prop "background-color" "red" ".a.b.c #c")]
      (is (identical? b (juice/compare-properties a b))))))

(deftest parse-css-test
  (let [[a b] (juice/parse-css "a, b { c: e; }")]
    (is (= "a" (first a)))
    (is (= [{:type "property" :name "c" :value "e"
             :position {:start {:line 1 :col 8} :end {:line 1 :col 12}}}]
           (second a)))
    (is (= (second a) (second b))))
  (let [[a b bed cab] (juice/parse-css (str/join "\n" ["a, b { c: e; }" "b.e #d { d: e; }" "c[a=b] { d: e; }"]))]
    (is (= (second a) (second b)))
    (is (= (map :name (second bed)) (map :name (second cab))))
    (is (= (map :value (second bed)) (map :value (second cab))))))

(deftest juice-test
  (testing "juice(html)"
    (is (= "<div style=\"color: red;\"></div>"
           (str/trim (juice/juice "<style>div{color:red;}</style><div/>")))))
  (testing "excluded properties"
    (is (= "<div a=\"b\" style=\"color: blue;\">woot</div>"
           (juice/juice "<div a=\"b\">woot</div>"
                        {:extra-css "div { color: blue; -webkit-font-smoothing: antialiased; }"
                         :excluded-properties ["-webkit-font-smoothing"]}))))
  (testing "extraCss"
    (is (= "<div a=\"b\" style=\"color: red;\">woot</div>"
           (juice/juice "<div a=\"b\">woot</div>" {:extra-css "div { color: red; }"}))))
  (testing "consecutive important rules"
    (is (= "<p><a style=\"color: red;\">woot</a></p>"
           (juice/inline-content "<p><a>woot</a></p>"
                                 "p a {color: red !important;} a {color: black !important;}"))))
  (testing "* specificity"
    (is (= "<div class=\"a\" style=\"margin: 0; padding: 20px;\"></div><div class=\"b\" style=\"padding: 0; margin: 0;\"></div>"
           (juice/inline-content "<div class=\"a\"></div><div class=\"b\"></div>"
                                 "* { margin: 0; padding: 0; } .b { margin: 0 !important; } .a { padding: 20px; }"))))
  (testing "style attribute priority"
    (is (= "<div style=\"color: red;\"></div>"
           (juice/inline-content "<div style=\"color: red;\"></div>" "div { color: black; }")))
    (is (= "<div style=\"color: black;\"></div>"
           (juice/inline-content "<div style=\"color: red;\"></div>" "div { color: black !important; }")))
    (is (= "<div style=\"color: red;\"></div>"
           (juice/inline-content "<div style=\"color: red !important;\"></div>" "div { color: black !important; }"))))
  (testing "preserved text order is stable"
    (is (= " @media (min-width: 320px) { div { color: green; } } @media (max-width: 640px) { div { color: blue; } } "
           (str/replace (juice/get-preserved-text
                         "div { color: red; } @media (min-width: 320px) { div { color: green; } } @media (max-width: 640px) { div { color: blue; } }"
                         {:media-queries true})
                        #"\s+" " ")))))

;; ---------------------------------------------------------------------------
;; 3. Comparisons with the JS library

(defn- js-juice
  "What yakread's juice cloud function returned."
  [html]
  (update-keys (js/juice html) keyword))

(defn- clj-juice
  "What yakread now does instead. juice() throws on some input; the cloud function caught
   that and returned an error."
  [html & [opts]]
  (try
    {:html (juice/juice html opts)}
    (catch Exception e
      {:html nil :error (ex-message e)})))

(deftest cases-match-js-test
  (when (js/available?)
    (doseq [case-name (case-names "")
            :let [{:keys [html css]} (read-case case-name)]]
      (testing case-name
        (is (= (get (js/juice-inline-content html css {}) "html")
               (juice/inline-content html css {})))
        (let [html (str "<style>" css "</style>" html)]
          (is (= (js-juice html) (clj-juice html))))))))

;; Generated emails. The HTML and CSS come from small vocabularies so that selectors match
;; often, and so the different parts of juice get exercised: specificity and !important,
;; repeated properties, inline styles, pseudo-classes and pseudo-elements, @media,
;; @font-face and @keyframes, width/height/table attributes, code blocks, and the
;; non-spec parser that juice uses (htmlparser2).

(def ^:private gen-tag
  (gen/elements ["div" "p" "span" "a" "table" "tr" "td" "th" "tbody" "img" "h1" "ul" "li"
                 "b" "center" "font" "br" "hr" "section" "style" "title" "head" "body"
                 "html" "svg" "path" "input" "button"]))

(def ^:private gen-class-name (gen/elements ["a" "b" "c" "btn" "x-y" "Big"]))

(def ^:private gen-attr
  (gen/one-of
   [(gen/fmap (fn [cs] (str "class=\"" (str/join " " cs) "\"")) (gen/vector gen-class-name 1 3))
    (gen/fmap #(str "id=\"" % "\"") gen-class-name)
    (gen/elements ["style=\"color: green\"" "style=\"padding:1px;color:blue !important\""
                   "style=\"\"" "width=\"10\"" "align=\"left\"" "href=\"#x\"" "title=\"t\""
                   "data-x=\"1\"" "disabled" "checked" "src=\"a.png\"" "class=\"\""
                   "STYLE=\"margin:0\"" "a='b'" "c=d" "e=\"&amp;\""])]))

(def ^:private gen-text
  (gen/elements ["hello" "a &amp; b" "x < y" "&nbsp;" " " "\n  " "{{ name }}" "<% x %>"
                 "café" "😀" "it's \"q\"" "" "&copy;"]))

(def ^:private gen-html-node
  (gen/recursive-gen
   (fn [inner]
     (gen/fmap (fn [[tag attrs kids self-close? close?]]
                 (str "<" tag (apply str (map #(str " " %) attrs))
                      (if self-close? " />" ">")
                      (apply str kids)
                      (when close? (str "</" tag ">"))))
               (gen/tuple gen-tag (gen/vector gen-attr 0 3) (gen/vector inner 0 4)
                          (gen/frequency [[1 (gen/return true)] [9 (gen/return false)]])
                          (gen/frequency [[9 (gen/return true)] [1 (gen/return false)]]))))
   (gen/one-of [gen-text (gen/elements ["<br>" "<!-- c -->" "<img src=x>" "</p>" "<p>"])])))

(def ^:private gen-selector-part
  (gen/one-of
   [gen-tag
    (gen/fmap #(str "." %) gen-class-name)
    (gen/fmap #(str "#" %) gen-class-name)
    (gen/fmap (fn [[t c]] (str t "." c)) (gen/tuple gen-tag gen-class-name))
    (gen/elements ["*" "[href]" "a[href=\"#x\"]" "[data-x=1]" "td:first-child" "li:last-child"
                   "p:not(.a)" "a:hover" "a:link" "a:visited" "p::before" "p::after"
                   "span:after" ".a::before" "tr:nth-child(2n+1)" "input:focus" "p:empty"
                   "div > p" "div p" "h1 + p" "p ~ span" "::selection" "p:first-letter"
                   ":root" "body" "html" "img[src$=png]"])]))

(def ^:private gen-selector
  (gen/fmap (fn [[sep parts]] (str/join sep parts))
            (gen/tuple (gen/elements [" " " > " ", " ","])
                       (gen/vector gen-selector-part 1 3))))

(def ^:private gen-declaration
  (gen/elements ["color: red" "color:blue" "color: #fff !important" "padding: 1px 2px"
                 "padding-bottom: 3px" "width: 100px" "width: 50%" "height: 20px"
                 "height: 10px !important" "background-color: #eee" "text-align: center"
                 "vertical-align: top" "background-image: url('a.png')"
                 "background-image: url(\"b.png\")" "background: linear-gradient(red, blue)"
                 "font-family: \"Helvetica Neue\", Arial" "content: \"x\"" "content: 'y'"
                 "content: attr(title)" "content: counter(c)" "counter-reset: c"
                 "counter-increment: c" "content: url(icon.png)" "margin: 0"
                 "COLOR: Red" "--var: 1" "border: 1px solid black" "font-size:12px;;"
                 "filter: progid:DXImageTransform.Microsoft.gradient(startColorstr='#000', endColorstr='#fff')"
                 "display: none" "color: rgb(1, 2, 3)" "x"]))

(def ^:private gen-rule
  (gen/one-of
   [(gen/fmap (fn [[sel decls]] (str sel " { " (str/join "; " decls) " }"))
              (gen/tuple gen-selector (gen/vector gen-declaration 0 4)))
    (gen/fmap (fn [[sel decls]] (str "@media (max-width: 600px) { " sel " { " (str/join "; " decls) " } }"))
              (gen/tuple gen-selector (gen/vector gen-declaration 1 2)))
    (gen/elements ["@font-face { font-family: 'X'; src: url(x.woff); }"
                   "@keyframes spin { from { color: red; } to { color: blue; } }"
                   "@import url(foo.css);" "/* comment */" "@charset \"utf-8\";"
                   "@-webkit-keyframes k { 0% { top: 0; } }"])]))

(def ^:private gen-css
  (gen/fmap #(str/join "\n" %) (gen/vector gen-rule 0 6)))

(def gen-email
  (gen/fmap (fn [[style-blocks body-nodes data-embed? wrap?]]
              (let [styles (apply str (for [css style-blocks]
                                        (str "<style" (when data-embed? " data-embed") ">" css "</style>")))
                    body (apply str body-nodes)]
                (if wrap?
                  (str "<!DOCTYPE html><html><head>" styles "</head><body>" body "</body></html>")
                  (str styles body))))
            (gen/tuple (gen/vector gen-css 0 2)
                       (gen/vector gen-html-node 0 6)
                       (gen/frequency [[1 (gen/return true)] [9 (gen/return false)]])
                       gen/boolean)))

(deftest generated-emails-match-js-test
  (when (js/available?)
    (let [result (tc/quick-check 500
                                 (prop/for-all [html gen-email]
                                   (= (js-juice html) (clj-juice html)))
                                 :seed 42
                                 :max-size 30)]
      (is (:pass? result)
          (pr-str (select-keys result [:fail :shrunk :seed]))))))

(def gen-options
  (gen/fmap (fn [vs] (into {} (remove (comp nil? second)) vs))
            (gen/tuple
             (gen/tuple (gen/return "applyStyleTags") (gen/elements [nil true false]))
             (gen/tuple (gen/return "removeStyleTags") (gen/elements [nil true false]))
             (gen/tuple (gen/return "preserveMediaQueries") (gen/elements [nil true false]))
             (gen/tuple (gen/return "preserveFontFaces") (gen/elements [nil true false]))
             (gen/tuple (gen/return "preserveKeyFrames") (gen/elements [nil true false]))
             (gen/tuple (gen/return "preservePseudos") (gen/elements [nil true false]))
             (gen/tuple (gen/return "preserveImportant") (gen/elements [nil true false]))
             (gen/tuple (gen/return "inlinePseudoElements") (gen/elements [nil true false]))
             (gen/tuple (gen/return "applyWidthAttributes") (gen/elements [nil true false]))
             (gen/tuple (gen/return "applyHeightAttributes") (gen/elements [nil true false]))
             (gen/tuple (gen/return "applyAttributesTableElements") (gen/elements [nil true false]))
             (gen/tuple (gen/return "insertPreservedExtraCss") (gen/elements [nil true false "p"]))
             (gen/tuple (gen/return "extraCss") (gen/one-of [(gen/return nil) gen-css])))))

(deftest generated-emails-with-options-match-js-test
  (when (js/available?)
    (let [result (tc/quick-check 300
                                 (prop/for-all [html gen-email
                                                options gen-options]
                                   (= (:html (update-keys (js/juice html options) keyword))
                                      (:html (clj-juice html (config->opts options)))))
                                 :seed 7
                                 :max-size 30)]
      (is (:pass? result)
          (pr-str (select-keys result [:fail :shrunk :seed]))))))
