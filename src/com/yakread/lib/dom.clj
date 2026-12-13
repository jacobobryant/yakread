(ns com.yakread.lib.dom
  "A small mutable DOM that behaves like jsdom where Readability depends on it.

   Documents are parsed with the validator.nu HTML5 parser, with scripting disabled like
   jsdom's default (so <noscript> content is parsed as markup). Serialization follows
   parse5, which jsdom uses for innerHTML."
  (:require
   [clojure.string :as str])
  (:import
   [java.io StringReader]
   [java.util ArrayList HashMap]
   [nu.validator.htmlparser.common DocumentMode XmlViolationPolicy]
   [nu.validator.htmlparser.impl CoalescingTreeBuilder HtmlAttributes Tokenizer]
   [nu.validator.htmlparser.io Driver]
   [org.xml.sax InputSource]))

(def html-ns "http://www.w3.org/1999/xhtml")
(def svg-ns "http://www.w3.org/2000/svg")
(def mathml-ns "http://www.w3.org/1998/Math/MathML")
(def xlink-ns "http://www.w3.org/1999/xlink")
(def xml-ns "http://www.w3.org/XML/1998/namespace")
(def xmlns-ns "http://www.w3.org/2000/xmlns/")

(def ^:const ELEMENT 1)
(def ^:const TEXT 3)
(def ^:const COMMENT 8)
(def ^:const DOCUMENT 9)
(def ^:const DOCTYPE 10)
(def ^:const FRAGMENT 11)

;; An attribute is a String array: [qualified-name value namespace local-name prefix].
(definterface INode
  (^long nodeType [])
  (^String ns [])
  (^String localName [])
  (parent [])
  (setParent [p])
  (^java.util.ArrayList kids [])
  (^String data [])
  (setData [^String d])
  (^java.util.ArrayList attrs [])
  (templateContent [])
  (setTemplateContent [c])
  (^java.util.HashMap props []))

(deftype Node [^long node-type
               ^String node-ns
               ^String local-name
               ^:unsynchronized-mutable parent-node
               ^ArrayList children
               ^:unsynchronized-mutable ^String node-data
               ^ArrayList attributes
               ^:unsynchronized-mutable template-content
               ^:unsynchronized-mutable ^HashMap properties]
  INode
  (nodeType [_] node-type)
  (ns [_] node-ns)
  (localName [_] local-name)
  (parent [_] parent-node)
  (setParent [_ p] (set! parent-node p))
  (kids [_] children)
  (data [_] node-data)
  (setData [_ d] (set! node-data d))
  (attrs [_] attributes)
  (templateContent [_] template-content)
  (setTemplateContent [_ c] (set! template-content c))
  (props [_]
    (when (nil? properties)
      (set! properties (HashMap.)))
    properties)
  Object
  (toString [this]
    (case node-type
      1 (str "<" local-name ">")
      3 (str "#text " (pr-str node-data))
      8 (str "#comment " (pr-str node-data))
      (str "#node " node-type))))

(defmethod print-method Node [^Node n ^java.io.Writer w]
  (.write w (str "#dom/node " (pr-str (.toString n)))))

;; ---------------------------------------------------------------------------
;; Construction

(defn- new-node ^Node [node-type ns local data]
  (Node. node-type ns local nil
         (when (#{ELEMENT DOCUMENT FRAGMENT} node-type) (ArrayList.))
         data
         (when (= node-type ELEMENT) (ArrayList.))
         nil
         nil))

(defn create-document ^Node []
  (new-node DOCUMENT nil nil nil))

(defn create-fragment ^Node []
  (new-node FRAGMENT nil nil nil))

(defn create-text ^Node [s]
  (new-node TEXT nil nil s))

(defn create-comment ^Node [s]
  (new-node COMMENT nil nil s))

(defn- create-element-ns ^Node [ns local]
  (let [el (new-node ELEMENT ns local nil)]
    (when (and (= ns html-ns) (= local "template"))
      (.setTemplateContent el (create-fragment)))
    el))

(defn- ascii-lower [^String s]
  (let [sb (StringBuilder. (count s))]
    (dotimes [i (count s)]
      (let [c (.charAt s i)]
        (.append sb (if (<= (int \A) (int c) (int \Z)) (char (+ (int c) 32)) c))))
    (str sb)))

(defn- ascii-upper [^String s]
  (let [sb (StringBuilder. (count s))]
    (dotimes [i (count s)]
      (let [c (.charAt s i)]
        (.append sb (if (<= (int \a) (int c) (int \z)) (char (- (int c) 32)) c))))
    (str sb)))

(defn create-element
  "Like document.createElement in an HTML document: the name is lowercased and the element
   is in the HTML namespace."
  ^Node [tag]
  (create-element-ns html-ns (ascii-lower tag)))

;; ---------------------------------------------------------------------------
;; Node accessors

(defn node-type ^long [^Node n] (.nodeType n))
(defn element? [n] (and (some? n) (= ELEMENT (node-type n))))
(defn text? [n] (and (some? n) (= TEXT (node-type n))))
(defn parent [^Node n] (.parent n))
(defn local-name [^Node n] (.localName n))
(defn namespace-uri [^Node n] (.ns n))
(defn html-element? [n] (and (element? n) (= html-ns (namespace-uri n))))
(defn data [^Node n] (.data n))
(defn props ^HashMap [^Node n] (.props n))

(defn tag-name
  "Element.tagName: uppercase for HTML elements, otherwise the qualified name. Nil for
   other nodes (like JS undefined)."
  [n]
  (when (element? n)
    (if (= html-ns (namespace-uri n))
      (ascii-upper (local-name n))
      (local-name n))))

(defn node-name [n]
  (case (int (node-type n))
    1 (tag-name n)
    3 "#text"
    8 "#comment"
    9 "#document"
    10 (data n)
    11 "#document-fragment"))

(defn- container
  "The node whose children are the content of n (a template's content fragment)."
  ^Node [^Node n]
  (or (.templateContent n) n))

(defn child-nodes
  "The children list of a node. This is the live list: copy it before mutating the tree."
  ^ArrayList [^Node n]
  (or (.kids n) (ArrayList.)))

(defn child-count ^long [^Node n]
  (if-some [k (.kids n)] (.size ^ArrayList k) 0))

(defn first-child [^Node n]
  (let [k (.kids n)]
    (when (and k (pos? (.size k))) (.get k 0))))

(defn last-child [^Node n]
  (let [k (.kids n)]
    (when (and k (pos? (.size k))) (.get k (dec (.size k))))))

(defn- index-in-parent ^long [^Node n]
  (if-some [^Node p (.parent n)]
    (let [^ArrayList k (.kids p)]
      (loop [i 0]
        (if (identical? (.get k i) n) i (recur (inc i)))))
    -1))

(defn next-sibling [^Node n]
  (when-some [^Node p (.parent n)]
    (let [^ArrayList k (.kids p)
          i (inc (index-in-parent n))]
      (when (< i (.size k)) (.get k i)))))

(defn previous-sibling [^Node n]
  (when-some [^Node p (.parent n)]
    (let [i (dec (index-in-parent n))]
      (when (<= 0 i) (.get ^ArrayList (.kids p) i)))))

(defn children
  "Element children, as a vector snapshot."
  [^Node n]
  (if-some [^ArrayList k (.kids n)]
    (let [size (.size k)]
      (loop [i 0 acc (transient [])]
        (if (< i size)
          (let [c (.get k i)]
            (recur (inc i) (if (element? c) (conj! acc c) acc)))
          (persistent! acc))))
    []))

(defn element-child-count ^long [^Node n]
  (if-some [^ArrayList k (.kids n)]
    (let [size (.size k)]
      (loop [i 0 cnt 0]
        (if (< i size)
          (recur (inc i) (if (element? (.get k i)) (inc cnt) cnt))
          cnt)))
    0))

(defn first-element-child [^Node n]
  (when-some [^ArrayList k (.kids n)]
    (let [size (.size k)]
      (loop [i 0]
        (when (< i size)
          (let [c (.get k i)]
            (if (element? c) c (recur (inc i)))))))))

(defn next-element-sibling [^Node n]
  (when-some [^Node p (.parent n)]
    (let [^ArrayList k (.kids p)
          size (.size k)]
      (loop [i (inc (index-in-parent n))]
        (when (< i size)
          (let [c (.get k i)]
            (if (element? c) c (recur (inc i)))))))))

(defn previous-element-sibling [^Node n]
  (when-some [^Node p (.parent n)]
    (let [^ArrayList k (.kids p)]
      (loop [i (dec (index-in-parent n))]
        (when (<= 0 i)
          (let [c (.get k i)]
            (if (element? c) c (recur (dec i)))))))))

(defn document-element [^Node doc]
  (first-element-child doc))

(defn body
  "document.body: the first body (or frameset) child of the html element."
  [^Node doc]
  (when-some [html (document-element doc)]
    (when (and (= html-ns (namespace-uri html)) (= "html" (local-name html)))
      (some #(when (and (= html-ns (namespace-uri %))
                        (#{"body" "frameset"} (local-name %)))
               %)
            (children html)))))

(defn head [^Node doc]
  (when-some [html (document-element doc)]
    (some #(when (and (= html-ns (namespace-uri %)) (= "head" (local-name %))) %)
          (children html))))

;; ---------------------------------------------------------------------------
;; Mutation

(defn remove-child! [^Node parent-node ^Node child]
  (let [^ArrayList k (.kids parent-node)
        i (index-in-parent child)]
    (.remove k (int i))
    (.setParent child nil)
    child))

(defn remove! [^Node n]
  (when-some [p (parent n)]
    (remove-child! p n)))

(defn append-child! [^Node parent-node ^Node child]
  (if (= FRAGMENT (node-type child))
    (doseq [c (vec (child-nodes child))]
      (append-child! parent-node c))
    (do
      (remove! child)
      (.add ^ArrayList (.kids parent-node) child)
      (.setParent child parent-node)))
  child)

(defn insert-before! [^Node parent-node ^Node child ^Node reference]
  (if (nil? reference)
    (append-child! parent-node child)
    (do
      (remove! child)
      (let [i (index-in-parent reference)]
        (.add ^ArrayList (.kids parent-node) (int i) child)
        (.setParent child parent-node))
      child)))

(defn replace-child!
  "parent.replaceChild(new-child, old-child)"
  [^Node parent-node ^Node new-child ^Node old-child]
  (if (identical? new-child old-child)
    old-child
    (do
      (remove! new-child)
      (let [i (index-in-parent old-child)]
        (.set ^ArrayList (.kids parent-node) (int i) new-child)
        (.setParent new-child parent-node)
        (.setParent old-child nil))
      old-child)))

(defn set-data! [^Node n s]
  (.setData n s))

;; ---------------------------------------------------------------------------
;; Attributes

(defn attributes
  "The attributes of an element as [name value] pairs, in order. The name is the qualified
   name."
  [^Node el]
  (if-some [^ArrayList a (.attrs el)]
    (mapv (fn [^"[Ljava.lang.String;" arr] [(aget arr 0) (aget arr 1)]) a)
    []))

(defn- find-attr ^"[Ljava.lang.String;" [^Node el ^String qname]
  (when-some [^ArrayList a (.attrs el)]
    (let [size (.size a)]
      (loop [i 0]
        (when (< i size)
          (let [^"[Ljava.lang.String;" arr (.get a i)]
            (if (= qname (aget arr 0)) arr (recur (inc i)))))))))

(defn- normalize-attr-name [el name]
  (if (= html-ns (namespace-uri el)) (ascii-lower name) name))

(defn get-attr
  "Element.getAttribute: returns nil when the attribute is missing."
  [el name]
  (when (element? el)
    (when-some [arr (find-attr el (normalize-attr-name el name))]
      (aget arr 1))))

(defn has-attr? [el name]
  (some? (find-attr el (normalize-attr-name el name))))

(def ^:private xml-name-start-char
  "[:A-Z_a-z\\x{C0}-\\x{D6}\\x{D8}-\\x{F6}\\x{F8}-\\x{2FF}\\x{370}-\\x{37D}\\x{37F}-\\x{1FFF}\\x{200C}-\\x{200D}\\x{2070}-\\x{218F}\\x{2C00}-\\x{2FEF}\\x{3001}-\\x{D7FF}\\x{F900}-\\x{FDCF}\\x{FDF0}-\\x{FFFD}\\x{10000}-\\x{EFFFF}]")

(def ^:private xml-name-re
  (re-pattern (str xml-name-start-char
                   "(?:" xml-name-start-char "|[-.0-9\\x{B7}\\x{300}-\\x{36F}\\x{203F}-\\x{2040}])*")))

(defn valid-xml-name? [s]
  (boolean (re-matches xml-name-re s)))

(defn set-attr!
  "Element.setAttribute. Throws if name isn't a valid XML Name, like the DOM does."
  [^Node el name value]
  (when-not (valid-xml-name? name)
    (throw (ex-info (str "Invalid attribute name: " name) {:type ::invalid-character})))
  (let [qname (normalize-attr-name el name)]
    (if-some [arr (find-attr el qname)]
      (aset arr 1 (str value))
      (.add ^ArrayList (.attrs el)
            (into-array String [qname (str value) nil qname nil]))))
  nil)

(defn remove-attr! [^Node el name]
  (let [qname (normalize-attr-name el name)]
    (when-some [^ArrayList a (.attrs el)]
      (let [size (.size a)]
        (loop [i 0]
          (when (< i size)
            (if (= qname (aget ^"[Ljava.lang.String;" (.get a i) 0))
              (.remove a (int i))
              (recur (inc i)))))))))

(defn copy-attrs-from-parser! [^Node el ^HtmlAttributes attrs only-new?]
  (let [^ArrayList a (.attrs el)]
    (dotimes [i (.getLength attrs)]
      (let [qname (.getQNameNoBoundsCheck attrs i)]
        (when-not (and only-new? (find-attr el qname))
          (.add a (into-array String [qname
                                      (.getValueNoBoundsCheck attrs i)
                                      (not-empty (.getURINoBoundsCheck attrs i))
                                      (.getLocalNameNoBoundsCheck attrs i)
                                      (.getPrefixNoBoundsCheck attrs i)])))))))

;; ---------------------------------------------------------------------------
;; Traversal

(defn descendant-elements
  "All descendant elements of n in tree order (not including n), as a vector. Template
   contents are not included, like in the DOM."
  [^Node n]
  (let [acc (ArrayList.)]
    (letfn [(walk [^Node n]
              (when-some [^ArrayList k (.kids n)]
                (dotimes [i (.size k)]
                  (let [c (.get k i)]
                    (when (element? c)
                      (.add acc c)
                      (walk c))))))]
      (walk n))
    (vec acc)))

(defn- matches-tag? [el ^String tag]
  (if (= html-ns (namespace-uri el))
    (= tag (local-name el))
    (= tag (local-name el))))

(defn elements-by-tag
  "Like querySelectorAll / getElementsByTagName with one or more lowercase tag names: a
   vector of descendant elements in tree order. \"*\" matches every element."
  [n tags]
  (let [tags (if (string? tags) [tags] tags)]
    (if (some #{"*"} tags)
      (descendant-elements n)
      (let [tag-set (set tags)]
        (filterv #(contains? tag-set (local-name %)) (descendant-elements n))))))

(defn first-by-tag [n tag]
  (letfn [(walk [^Node n]
            (when-some [^ArrayList k (.kids n)]
              (let [size (.size k)]
                (loop [i 0]
                  (when (< i size)
                    (let [c (.get k i)]
                      (or (when (element? c)
                            (if (matches-tag? c tag) c (walk c)))
                          (recur (inc i)))))))))]
    (walk n)))

(defn text-content
  "Node.textContent. Nil for documents and doctypes."
  [^Node n]
  (case (int (.nodeType n))
    (3 8) (.data n)
    (1 11) (let [sb (StringBuilder.)]
             (letfn [(walk [^Node n]
                       (when-some [^ArrayList k (.kids n)]
                         (dotimes [i (.size k)]
                           (let [^Node c (.get k i)
                                 t (.nodeType c)]
                             (cond
                               (= t TEXT) (.append sb (.data c))
                               (= t ELEMENT) (walk c))))))]
               (walk n))
             (str sb))
    nil))

(defn set-text-content! [^Node n s]
  (let [^ArrayList k (.kids n)]
    (doseq [c (vec k)] (.setParent ^Node c nil))
    (.clear k)
    (when-not (empty? s)
      (append-child! n (create-text s)))))

;; ---------------------------------------------------------------------------
;; Parsing

(defn- tree-builder [^Node doc]
  (let [mode (atom nil)
        append-text! (fn [^Node parent-node ^String text]
                       (let [parent-node (container parent-node)
                             last-node (last-child parent-node)]
                         (if (text? last-node)
                           (.setData ^Node last-node (str (data last-node) text))
                           (append-child! parent-node (create-text text)))))
        create (fn [ns name attrs]
                 (doto (create-element-ns ns name)
                   (copy-attrs-from-parser! attrs false)))
        foster-parent! (fn [child table stack-parent]
                         (if-some [p (parent table)]
                           (insert-before! p child table)
                           (append-child! (container stack-parent) child)))]
    [mode
     (proxy [CoalescingTreeBuilder] []
       (createElement
         ([ns name attrs _intended-parent]
          (create ns name attrs))
         ([ns name attrs _form _intended-parent]
          (create ns name attrs)))
       (createHtmlElementSetAsRoot [attrs]
         (let [el (create html-ns "html" attrs)]
           (append-child! doc el)
           el))
       (detachFromParent [el]
         (remove! el))
       (hasChildren [el]
         (pos? (child-count (container el))))
       (appendElement [child new-parent]
         (append-child! (container new-parent) child))
       (appendChildrenToNewParent [old-parent new-parent]
         (let [old-parent (container old-parent)
               new-parent (container new-parent)]
           (doseq [c (vec (child-nodes old-parent))]
             (append-child! new-parent c))))
       (insertFosterParentedChild [child table stack-parent]
         (foster-parent! child table stack-parent))
       (createAndInsertFosterParentedElement
         ([ns name attrs table stack-parent]
          (doto (create ns name attrs)
            (foster-parent! table stack-parent)))
         ([ns name attrs _form table stack-parent]
          (doto (create ns name attrs)
            (foster-parent! table stack-parent))))
       (insertFosterParentedCharacters [text table stack-parent]
         (if-some [p (parent table)]
           (let [prev (previous-sibling table)]
             (if (text? prev)
               (.setData ^Node prev (str (data prev) text))
               ;; jsdom's parse5 adapter calls parentNode._append(textNode, referenceNode),
               ;; but _append ignores the second argument: the text goes at the end of the
               ;; parent, as a new text node.
               (append-child! p (create-text text))))
           (append-text! stack-parent text)))
       (appendCharacters [parent-node text]
         (append-text! parent-node text))
       (appendComment [parent-node text]
         (append-child! (container parent-node) (create-comment text)))
       (appendCommentToDocument [text]
         (append-child! doc (create-comment text)))
       (addAttributesToElement [el attrs]
         (copy-attrs-from-parser! el attrs true))
       (appendDoctypeToDocument [name _public-id _system-id]
         (append-child! doc (new-node DOCTYPE nil nil name)))
       (documentMode [m _public-id _system-id]
         (reset! mode m)))]))

(defn- bom-preserving-reader
  "jsdom keeps a leading U+FEFF as text when it's given a string, but the Driver drops a
   U+FEFF at the start of its first read. So the first read returns no characters."
  ^java.io.Reader [^String html]
  (let [r (StringReader. html)
        first-read (volatile! true)]
    (proxy [java.io.Reader] []
      (read
        ([] (.read r))
        ([cbuf] (.read ^java.io.Reader this ^chars cbuf 0 (alength ^chars cbuf)))
        ([cbuf off len]
         (if @first-read
           (do (vreset! first-read false) 0)
           (.read r ^chars cbuf (int off) (int len)))))
      (close [] (.close r)))))

(defn- run-parser! [tb html]
  (let [driver (Driver. (Tokenizer. tb false))]
    (doto driver
      (.setCommentPolicy XmlViolationPolicy/ALLOW)
      (.setContentSpacePolicy XmlViolationPolicy/ALLOW)
      (.setXmlnsPolicy XmlViolationPolicy/ALLOW)
      (.setNamePolicy XmlViolationPolicy/ALLOW)
      (.setMappingLangToXmlLang false))
    (doto ^CoalescingTreeBuilder tb
      (.setNamePolicy XmlViolationPolicy/ALLOW)
      (.setScriptingEnabled false)
      (.setReportingDoctype true)
      (.setIgnoringComments false))
    (.tokenize driver (InputSource. (bom-preserving-reader html)))))

(defn parse
  "Parses an HTML document. The returned document node has the document's quirks mode in
   its props under \"quirks\"."
  ^Node [html]
  (let [doc (create-document)
        [mode tb] (tree-builder doc)]
    (run-parser! tb (or html ""))
    (.put (props doc) "quirks" (boolean (= DocumentMode/QUIRKS_MODE @mode)))
    doc))

(declare ^:private parse-fragment*)

(def ^:private in-body-contexts
  "HTML context elements for which fragment parsing starts in the \"in body\" insertion
   mode with the tokenizer in the data state."
  #{"body" "div" "p" "span" "section" "article" "main" "header" "footer" "aside" "nav"
    "figure" "picture" "blockquote" "li" "ul" "ol" "dl" "dd" "dt" "a" "b" "i" "em" "strong"
    "h1" "h2" "h3" "h4" "h5" "h6" "pre" "center" "font" "small" "big" "code" "address"})

(defn parse-fragment
  "The HTML fragment parsing algorithm, with context element context. Returns the parsed
   nodes as a vector."
  [html context quirks]
  (if (and (= html-ns (namespace-uri context)) (contains? in-body-contexts (local-name context)))
    ;; validator.nu implements an older version of the spec, where an HTML start tag in
    ;; foreign content (like <svg><span>) doesn't break out of it when parsing a fragment.
    ;; parse5 (and so jsdom) breaks out. For these contexts, parsing a whole document gives
    ;; the same result as fragment parsing, except for <html>, <body>, <frameset>, </body>
    ;; and </html> tags, which an element's serialized contents can't contain.
    (let [doc (parse (str (when-not quirks "<!DOCTYPE html>") "<body>" html))
          body (body doc)
          nodes (vec (child-nodes body))]
      (doseq [n nodes] (remove! n))
      nodes)
    (parse-fragment* html context quirks)))

(defn- parse-fragment*
  [html context quirks]
  (let [doc (create-document)
        [_ ^CoalescingTreeBuilder tb] (tree-builder doc)]
    (.setFragmentContext tb
                         (.intern ^String (local-name context))
                         (.intern ^String (namespace-uri context))
                         nil
                         (boolean quirks))
    (run-parser! tb (or html ""))
    (let [root (document-element doc)
          nodes (vec (child-nodes root))]
      (doseq [n nodes] (remove! n))
      nodes)))

(defn owner-quirks? [n]
  (loop [n n]
    (cond
      (nil? n) false
      (= DOCUMENT (node-type n)) (boolean (.get (props n) "quirks"))
      :else (recur (parent n)))))

(defn set-inner-html!
  "Element.innerHTML setter. quirks is the owner document's quirks mode."
  [^Node el html quirks]
  (let [nodes (parse-fragment html el quirks)
        target (container el)]
    (doseq [c (vec (child-nodes target))]
      (remove! c))
    (doseq [n nodes]
      (append-child! target n))))

;; ---------------------------------------------------------------------------
;; Serialization (parse5's serializer, as used by jsdom)

(def void-elements
  #{"area" "base" "basefont" "bgsound" "br" "col" "embed" "frame" "hr" "img" "input"
    "keygen" "link" "meta" "param" "source" "track" "wbr"})

(def ^:private unescaped-text-parents
  #{"style" "script" "xmp" "iframe" "noembed" "noframes" "plaintext"})

(defn- escape-text [^String s ^StringBuilder sb]
  (dotimes [i (count s)]
    (let [c (.charAt s i)]
      (case (int c)
        38 (.append sb "&amp;")
        60 (.append sb "&lt;")
        62 (.append sb "&gt;")
        160 (.append sb "&nbsp;")
        (.append sb c)))))

(defn- escape-attr [^String s ^StringBuilder sb]
  (dotimes [i (count s)]
    (let [c (.charAt s i)]
      (case (int c)
        38 (.append sb "&amp;")
        34 (.append sb "&quot;")
        160 (.append sb "&nbsp;")
        (.append sb c)))))

(defn- attr-serialized-name [^"[Ljava.lang.String;" arr]
  (let [ns (aget arr 2)
        local (aget arr 3)]
    (cond
      (nil? ns) (aget arr 0)
      (= ns xml-ns) (str "xml:" local)
      (= ns xmlns-ns) (if (= local "xmlns") "xmlns" (str "xmlns:" local))
      (= ns xlink-ns) (str "xlink:" local)
      :else (str (aget arr 4) ":" local))))

(declare serialize-children)

(defn- serialize-node [^Node n ^StringBuilder sb]
  (case (int (.nodeType n))
    1 (let [tag (local-name n)]
        (.append sb "<")
        (.append sb tag)
        (doseq [^"[Ljava.lang.String;" arr (.attrs n)]
          (.append sb " ")
          (.append sb (attr-serialized-name arr))
          (.append sb "=\"")
          (escape-attr (aget arr 1) sb)
          (.append sb "\""))
        (.append sb ">")
        (when-not (and (= html-ns (namespace-uri n)) (void-elements tag))
          (serialize-children n sb)
          (.append sb "</")
          (.append sb tag)
          (.append sb ">")))
    3 (let [p (parent n)]
        (if (and (element? p)
                 (= html-ns (namespace-uri p))
                 (unescaped-text-parents (local-name p)))
          (.append sb (data n))
          (escape-text (data n) sb)))
    8 (do (.append sb "<!--") (.append sb (data n)) (.append sb "-->"))
    10 (do (.append sb "<!DOCTYPE ") (.append sb (data n)) (.append sb ">"))
    nil))

(defn- serialize-children [^Node n ^StringBuilder sb]
  (let [^ArrayList k (.kids (container n))]
    (dotimes [i (.size k)]
      (serialize-node (.get k i) sb))))

(defn inner-html [^Node n]
  (if (and (= html-ns (namespace-uri n)) (void-elements (local-name n)))
    ""
    (let [sb (StringBuilder.)]
      (serialize-children n sb)
      (str sb))))

(defn outer-html [^Node n]
  (let [sb (StringBuilder.)]
    (serialize-node n sb)
    (str sb)))
