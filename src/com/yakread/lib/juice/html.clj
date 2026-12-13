(ns com.yakread.lib.juice.html
  "The HTML handling that juice 8.1.0 gets from cheerio 1.0.0-rc.10: a port of htmlparser2
   6.1.0 (with decodeEntities false, as juice uses it), the domhandler 4 tree it builds,
   dom-serializer 1.4.1, and the few cheerio and domutils operations juice needs.

   htmlparser2 isn't a spec-compliant HTML parser, and juice's output depends on its
   quirks, so this follows it closely instead of using a spec-compliant parser.

   htmlparser2, domhandler, domutils and dom-serializer are Copyright (c) Felix Böhm, and
   cheerio is Copyright (c) 2022 The Cheerio contributors, all under the MIT license."
  (:require
   [clojure.string :as str])
  (:import
   [java.util ArrayList HashMap LinkedHashMap]))

;; ---------------------------------------------------------------------------
;; JS objects. Some keys of a JS object come out in a different order than they were
;; added: integer-like keys come first, in numeric order. Attributes and juice's style
;; properties are JS objects, and their order shows in the output.

(defn- array-index? [^String k]
  (and (re-matches #"0|[1-9][0-9]{0,9}" k)
       (< (Long/parseLong k) 4294967295)))

(defn js-object ^LinkedHashMap [] (LinkedHashMap.))

(defn js-keys
  "Object.keys order."
  [^LinkedHashMap m]
  (if (nil? m)
    []
    (let [ks (vec (.keySet m))
          {ints true others false} (group-by #(boolean (array-index? %)) ks)]
      (if (empty? ints)
        ks
        (into (vec (sort-by #(Long/parseLong %) ints)) others)))))

;; ---------------------------------------------------------------------------
;; Nodes (domhandler)

(definterface INode
  (getType [])
  (setType [t])
  (getName [])
  (setName [n])
  (getAttribs [])
  (getChildren [])
  (getParent [])
  (setParent [p])
  (getData [])
  (setData [d])
  (getProps []))

(deftype Node [^:volatile-mutable type
               ^:volatile-mutable name
               ^LinkedHashMap attribs
               ^ArrayList kids
               ^:volatile-mutable parent
               ^:volatile-mutable data
               ^:volatile-mutable ^HashMap props]
  INode
  (getType [_] type)
  (setType [_ t] (set! type t))
  (getName [_] name)
  (setName [_ n] (set! name n))
  (getAttribs [_] attribs)
  (getChildren [_] kids)
  (getParent [_] parent)
  (setParent [_ p] (set! parent p))
  (getData [_] data)
  (setData [_ d] (set! data d))
  (getProps [_]
    (when (nil? props) (set! props (HashMap.)))
    props)
  Object
  (toString [_] (str "#<Node " type " " (or name (pr-str data)) ">")))

(defn node-type [^Node n] (.getType n))
(defn node-name [^Node n] (.getName n))
(defn set-name! [^Node n name] (.setName n name))
(defn attribs ^LinkedHashMap [^Node n] (.getAttribs n))
(defn children ^ArrayList [^Node n] (.getChildren n))
(defn parent [^Node n] (.getParent n))
(defn data [^Node n] (.getData n))
(defn set-data! [^Node n d] (.setData n d))
(defn props ^HashMap [^Node n] (.getProps n))

(defn tag?
  "domhandler's isTag: elements, including <script> and <style>."
  [n]
  (and (instance? Node n) (contains? #{:tag :script :style} (node-type n))))

(defn text? [n] (and (instance? Node n) (= :text (node-type n))))

(defn has-children? [n]
  (and (instance? Node n) (some? (children n))))

(defn create-document ^Node []
  (Node. :root nil nil (ArrayList.) nil nil nil))

(defn create-element ^Node [name ^LinkedHashMap attrs]
  (Node. (case name "script" :script "style" :style :tag)
         name (or attrs (js-object)) (ArrayList.) nil nil nil))

(defn create-text ^Node [s]
  (Node. :text nil nil nil nil s nil))

(defn- create-comment ^Node [s]
  (Node. :comment nil nil nil nil s nil))

(defn- create-directive ^Node [name s]
  (Node. :directive name nil nil nil s nil))

(defn- add-node! [^Node parent-node ^Node node]
  (.add (children parent-node) node)
  (.setParent node parent-node))

(defn siblings
  "domutils getSiblings."
  [^Node n]
  (if-some [p (parent n)]
    (children p)
    [n]))

(defn prev-sibling [^Node n]
  (when-some [p (parent n)]
    (let [k (children p)
          i (.indexOf k n)]
      (when (pos? i) (.get k (dec i))))))

;; ---------------------------------------------------------------------------
;; Parsing (htmlparser2's Tokenizer and Parser, and domhandler)

(defn- ws? [c]
  (case c (\space \newline \tab \formfeed \return) true false))

(defn- ascii-alpha? [c]
  (or (<= (int \a) (int c) (int \z)) (<= (int \A) (int c) (int \Z))))

(def ^:private form-tags #{"input" "option" "optgroup" "select" "button" "datalist" "textarea"})

(def ^:private open-implies-close
  (let [p #{"p"}]
    (merge {"tr" #{"tr" "th" "td"}
            "th" #{"th"}
            "td" #{"thead" "th" "td"}
            "body" #{"head" "link" "script"}
            "li" #{"li"}
            "option" #{"option"}
            "optgroup" #{"optgroup" "option"}
            "dd" #{"dt" "dd"}
            "dt" #{"dt" "dd"}
            "rt" #{"rt" "rp"}
            "rp" #{"rt" "rp"}
            "tbody" #{"thead" "tbody"}
            "tfoot" #{"thead" "tbody"}}
           (zipmap ["select" "input" "output" "button" "datalist" "textarea"] (repeat form-tags))
           (zipmap ["p" "h1" "h2" "h3" "h4" "h5" "h6" "address" "article" "aside" "blockquote"
                    "details" "div" "dl" "fieldset" "figcaption" "figure" "footer" "form"
                    "header" "hr" "main" "nav" "ol" "pre" "section" "table" "ul"]
                   (repeat p)))))

(def void-elements
  #{"area" "base" "basefont" "br" "col" "command" "embed" "frame" "hr" "img" "input"
    "isindex" "keygen" "link" "meta" "param" "source" "track" "wbr"})

(def ^:private foreign-context-elements #{"math" "svg"})

;; "foreignObject" never matches, because tag names are lowercased.
(def ^:private html-integration-elements
  #{"mi" "mo" "mn" "ms" "mtext" "annotation-xml" "foreignObject" "desc" "title"})

(defn- js-lower [^String s] (.toLowerCase s java.util.Locale/ROOT))

(defn- js-substring
  "String.prototype.substring"
  [^String s start end]
  (let [n (count s)
        clamp #(max 0 (min n %))
        a (clamp start)
        b (clamp end)]
    (subs s (min a b) (max a b))))

(defn- js-substr-from
  "String.prototype.substr(start)"
  [^String s start]
  (let [n (count s)
        start (if (neg? start) (max 0 (+ n start)) (min start n))]
    (subs s start)))

;; Tokenizer states (the numbers don't matter, but they match htmlparser2's).
(def ^:private TEXT 1)
(def ^:private BEFORE-TAG-NAME 2)
(def ^:private IN-TAG-NAME 3)
(def ^:private IN-SELF-CLOSING-TAG 4)
(def ^:private BEFORE-CLOSING-TAG-NAME 5)
(def ^:private IN-CLOSING-TAG-NAME 6)
(def ^:private AFTER-CLOSING-TAG-NAME 7)
(def ^:private BEFORE-ATTRIBUTE-NAME 8)
(def ^:private IN-ATTRIBUTE-NAME 9)
(def ^:private AFTER-ATTRIBUTE-NAME 10)
(def ^:private BEFORE-ATTRIBUTE-VALUE 11)
(def ^:private IN-ATTRIBUTE-VALUE-DQ 12)
(def ^:private IN-ATTRIBUTE-VALUE-SQ 13)
(def ^:private IN-ATTRIBUTE-VALUE-NQ 14)
(def ^:private BEFORE-DECLARATION 15)
(def ^:private IN-DECLARATION 16)
(def ^:private IN-PROCESSING-INSTRUCTION 17)
(def ^:private BEFORE-COMMENT 18)
(def ^:private IN-COMMENT 19)
(def ^:private IN-SPECIAL-COMMENT 20)
(def ^:private AFTER-COMMENT-1 21)
(def ^:private AFTER-COMMENT-2 22)
(def ^:private BEFORE-CDATA-1 23)
(def ^:private BEFORE-CDATA-2 24)
(def ^:private BEFORE-CDATA-3 25)
(def ^:private BEFORE-CDATA-4 26)
(def ^:private BEFORE-CDATA-5 27)
(def ^:private BEFORE-CDATA-6 28)
(def ^:private IN-CDATA 29)
(def ^:private AFTER-CDATA-1 30)
(def ^:private AFTER-CDATA-2 31)
(def ^:private BEFORE-SPECIAL-S 32)
(def ^:private BEFORE-SPECIAL-S-END 33)
(def ^:private BEFORE-SCRIPT-1 34)
(def ^:private BEFORE-SCRIPT-2 35)
(def ^:private BEFORE-SCRIPT-3 36)
(def ^:private BEFORE-SCRIPT-4 37)
(def ^:private BEFORE-SCRIPT-5 38)
(def ^:private AFTER-SCRIPT-1 39)
(def ^:private AFTER-SCRIPT-2 40)
(def ^:private AFTER-SCRIPT-3 41)
(def ^:private AFTER-SCRIPT-4 42)
(def ^:private AFTER-SCRIPT-5 43)
(def ^:private BEFORE-STYLE-1 44)
(def ^:private BEFORE-STYLE-2 45)
(def ^:private BEFORE-STYLE-3 46)
(def ^:private BEFORE-STYLE-4 47)
(def ^:private AFTER-STYLE-1 48)
(def ^:private AFTER-STYLE-2 49)
(def ^:private AFTER-STYLE-3 50)
(def ^:private AFTER-STYLE-4 51)
(def ^:private BEFORE-SPECIAL-T 52)
(def ^:private BEFORE-SPECIAL-T-END 53)
(def ^:private BEFORE-TITLE-1 54)
(def ^:private BEFORE-TITLE-2 55)
(def ^:private BEFORE-TITLE-3 56)
(def ^:private BEFORE-TITLE-4 57)
(def ^:private AFTER-TITLE-1 58)
(def ^:private AFTER-TITLE-2 59)
(def ^:private AFTER-TITLE-3 60)
(def ^:private AFTER-TITLE-4 61)

(def ^:private SPECIAL-NONE 1)
(def ^:private SPECIAL-SCRIPT 2)
(def ^:private SPECIAL-STYLE 3)
(def ^:private SPECIAL-TITLE 4)

;; ifElseState(upper, SUCCESS, FAILURE) and consumeSpecialNameChar(upper, NEXT_STATE):
;; [upper success failure]; failure nil means "back to IN-TAG-NAME" (consumeSpecialNameChar).
(def ^:private char-states
  {BEFORE-CDATA-1 [\C BEFORE-CDATA-2 IN-DECLARATION]
   BEFORE-CDATA-2 [\D BEFORE-CDATA-3 IN-DECLARATION]
   BEFORE-CDATA-3 [\A BEFORE-CDATA-4 IN-DECLARATION]
   BEFORE-CDATA-4 [\T BEFORE-CDATA-5 IN-DECLARATION]
   BEFORE-CDATA-5 [\A BEFORE-CDATA-6 IN-DECLARATION]
   BEFORE-SCRIPT-1 [\R BEFORE-SCRIPT-2 nil]
   BEFORE-SCRIPT-2 [\I BEFORE-SCRIPT-3 nil]
   BEFORE-SCRIPT-3 [\P BEFORE-SCRIPT-4 nil]
   BEFORE-SCRIPT-4 [\T BEFORE-SCRIPT-5 nil]
   AFTER-SCRIPT-1 [\R AFTER-SCRIPT-2 TEXT]
   AFTER-SCRIPT-2 [\I AFTER-SCRIPT-3 TEXT]
   AFTER-SCRIPT-3 [\P AFTER-SCRIPT-4 TEXT]
   AFTER-SCRIPT-4 [\T AFTER-SCRIPT-5 TEXT]
   BEFORE-STYLE-1 [\Y BEFORE-STYLE-2 nil]
   BEFORE-STYLE-2 [\L BEFORE-STYLE-3 nil]
   BEFORE-STYLE-3 [\E BEFORE-STYLE-4 nil]
   AFTER-STYLE-1 [\Y AFTER-STYLE-2 TEXT]
   AFTER-STYLE-2 [\L AFTER-STYLE-3 TEXT]
   AFTER-STYLE-3 [\E AFTER-STYLE-4 TEXT]
   BEFORE-SPECIAL-T [\I BEFORE-TITLE-1 nil]
   BEFORE-TITLE-1 [\T BEFORE-TITLE-2 nil]
   BEFORE-TITLE-2 [\L BEFORE-TITLE-3 nil]
   BEFORE-TITLE-3 [\E BEFORE-TITLE-4 nil]
   BEFORE-SPECIAL-T-END [\I AFTER-TITLE-1 TEXT]
   AFTER-TITLE-1 [\T AFTER-TITLE-2 TEXT]
   AFTER-TITLE-2 [\L AFTER-TITLE-3 TEXT]
   AFTER-TITLE-3 [\E AFTER-TITLE-4 TEXT]})

(defn- tokenize
  "htmlparser2's Tokenizer with decodeEntities false and xmlMode false, run on the whole
   input at once (write + end). cbs is a map of callbacks."
  [^String input {:keys [ontext onopentagname onopentagend onclosetag onselfclosingtag
                         onattribname onattribdata onattribend ondeclaration
                         onprocessinginstruction oncomment oncdata onend]}]
  (let [buffer (volatile! input)
        state (volatile! TEXT)
        section-start (volatile! 0)
        index (volatile! 0)
        special (volatile! SPECIAL-NONE)
        get-section #(js-substring @buffer @section-start @index)
        emit-token (fn [cb] (cb (get-section)) (vreset! section-start -1))
        before-special-last (fn [c sp]
                              (when (or (= c \/) (= c \>) (ws? c))
                                (vreset! special sp))
                              (vreset! state IN-TAG-NAME)
                              (vswap! index dec))
        after-special-last (fn [c offset]
                             (if (or (= c \>) (ws? c))
                               (do (vreset! special SPECIAL-NONE)
                                   (vreset! state IN-CLOSING-TAG-NAME)
                                   (vreset! section-start (- @index offset))
                                   (vswap! index dec))
                               (vreset! state TEXT)))
        handle-in-attribute-value (fn [c quote]
                                    (when (= c quote)
                                      (emit-token onattribdata)
                                      (onattribend (str quote))
                                      (vreset! state BEFORE-ATTRIBUTE-NAME)))]
    (while (< @index (count @buffer))
      (let [^String buf @buffer
            c (.charAt buf (int @index))
            s (long @state)]
        (cond
          (= s TEXT)
          (when (= c \<)
            (when (> @index @section-start)
              (ontext (get-section)))
            (vreset! state BEFORE-TAG-NAME)
            (vreset! section-start @index))

          (= s BEFORE-TAG-NAME)
          (cond
            (= c \/) (vreset! state BEFORE-CLOSING-TAG-NAME)
            (= c \<) (do (ontext (get-section))
                         (vreset! section-start @index))
            (or (= c \>) (not= @special SPECIAL-NONE) (ws? c)) (vreset! state TEXT)
            (= c \!) (do (vreset! state BEFORE-DECLARATION)
                         (vreset! section-start (inc @index)))
            (= c \?) (do (vreset! state IN-PROCESSING-INSTRUCTION)
                         (vreset! section-start (inc @index)))
            (not (ascii-alpha? c)) (vreset! state TEXT)
            :else (do (vreset! state (case c
                                       (\s \S) BEFORE-SPECIAL-S
                                       (\t \T) BEFORE-SPECIAL-T
                                       IN-TAG-NAME))
                      (vreset! section-start @index)))

          (= s IN-TAG-NAME)
          (when (or (= c \/) (= c \>) (ws? c))
            (emit-token onopentagname)
            (vreset! state BEFORE-ATTRIBUTE-NAME)
            (vswap! index dec))

          (= s BEFORE-CLOSING-TAG-NAME)
          (cond
            (ws? c) nil
            (= c \>) (vreset! state TEXT)
            (not= @special SPECIAL-NONE)
            (cond
              (and (not= @special SPECIAL-TITLE) (or (= c \s) (= c \S)))
              (vreset! state BEFORE-SPECIAL-S-END)
              (and (= @special SPECIAL-TITLE) (or (= c \t) (= c \T)))
              (vreset! state BEFORE-SPECIAL-T-END)
              :else (do (vreset! state TEXT)
                        (vswap! index dec)))
            (not (ascii-alpha? c)) (do (vreset! state IN-SPECIAL-COMMENT)
                                       (vreset! section-start @index))
            :else (do (vreset! state IN-CLOSING-TAG-NAME)
                      (vreset! section-start @index)))

          (= s IN-CLOSING-TAG-NAME)
          (when (or (= c \>) (ws? c))
            (emit-token onclosetag)
            (vreset! state AFTER-CLOSING-TAG-NAME)
            (vswap! index dec))

          (= s AFTER-CLOSING-TAG-NAME)
          (when (= c \>)
            (vreset! state TEXT)
            (vreset! section-start (inc @index)))

          (= s BEFORE-ATTRIBUTE-NAME)
          (cond
            (= c \>) (do (onopentagend)
                         (vreset! state TEXT)
                         (vreset! section-start (inc @index)))
            (= c \/) (vreset! state IN-SELF-CLOSING-TAG)
            (not (ws? c)) (do (vreset! state IN-ATTRIBUTE-NAME)
                              (vreset! section-start @index)))

          (= s IN-SELF-CLOSING-TAG)
          (cond
            (= c \>) (do (onselfclosingtag)
                         (vreset! state TEXT)
                         (vreset! section-start (inc @index))
                         (vreset! special SPECIAL-NONE))
            (not (ws? c)) (do (vreset! state BEFORE-ATTRIBUTE-NAME)
                              (vswap! index dec)))

          (= s IN-ATTRIBUTE-NAME)
          (when (or (= c \=) (= c \/) (= c \>) (ws? c))
            (onattribname (get-section))
            (vreset! section-start -1)
            (vreset! state AFTER-ATTRIBUTE-NAME)
            (vswap! index dec))

          (= s AFTER-ATTRIBUTE-NAME)
          (cond
            (= c \=) (vreset! state BEFORE-ATTRIBUTE-VALUE)
            (or (= c \/) (= c \>)) (do (onattribend nil)
                                       (vreset! state BEFORE-ATTRIBUTE-NAME)
                                       (vswap! index dec))
            (not (ws? c)) (do (onattribend nil)
                              (vreset! state IN-ATTRIBUTE-NAME)
                              (vreset! section-start @index)))

          (= s BEFORE-ATTRIBUTE-VALUE)
          (cond
            (= c \") (do (vreset! state IN-ATTRIBUTE-VALUE-DQ)
                         (vreset! section-start (inc @index)))
            (= c \') (do (vreset! state IN-ATTRIBUTE-VALUE-SQ)
                         (vreset! section-start (inc @index)))
            (not (ws? c)) (do (vreset! state IN-ATTRIBUTE-VALUE-NQ)
                              (vreset! section-start @index)
                              (vswap! index dec)))

          (= s IN-ATTRIBUTE-VALUE-DQ) (handle-in-attribute-value c \")
          (= s IN-ATTRIBUTE-VALUE-SQ) (handle-in-attribute-value c \')

          (= s IN-ATTRIBUTE-VALUE-NQ)
          (when (or (ws? c) (= c \>))
            (emit-token onattribdata)
            (onattribend nil)
            (vreset! state BEFORE-ATTRIBUTE-NAME)
            (vswap! index dec))

          (= s BEFORE-DECLARATION)
          (vreset! state (case c \[ BEFORE-CDATA-1 \- BEFORE-COMMENT IN-DECLARATION))

          (= s IN-DECLARATION)
          (when (= c \>)
            (ondeclaration (get-section))
            (vreset! state TEXT)
            (vreset! section-start (inc @index)))

          (= s IN-PROCESSING-INSTRUCTION)
          (when (= c \>)
            (onprocessinginstruction (get-section))
            (vreset! state TEXT)
            (vreset! section-start (inc @index)))

          (= s BEFORE-COMMENT)
          (if (= c \-)
            (do (vreset! state IN-COMMENT)
                (vreset! section-start (inc @index)))
            (vreset! state IN-DECLARATION))

          (= s IN-COMMENT)
          (when (= c \-) (vreset! state AFTER-COMMENT-1))

          (= s IN-SPECIAL-COMMENT)
          (when (= c \>)
            (oncomment (js-substring @buffer @section-start @index))
            (vreset! state TEXT)
            (vreset! section-start (inc @index)))

          (= s AFTER-COMMENT-1)
          (vreset! state (if (= c \-) AFTER-COMMENT-2 IN-COMMENT))

          (= s AFTER-COMMENT-2)
          (cond
            (= c \>) (do (oncomment (js-substring @buffer @section-start (- @index 2)))
                         (vreset! state TEXT)
                         (vreset! section-start (inc @index)))
            (not= c \-) (vreset! state IN-COMMENT))

          (= s BEFORE-CDATA-6)
          (if (= c \[)
            (do (vreset! state IN-CDATA)
                (vreset! section-start (inc @index)))
            (do (vreset! state IN-DECLARATION)
                (vswap! index dec)))

          (= s IN-CDATA)
          (when (= c \]) (vreset! state AFTER-CDATA-1))

          (= s AFTER-CDATA-1)
          (vreset! state (if (= c \]) AFTER-CDATA-2 IN-CDATA))

          (= s AFTER-CDATA-2)
          (cond
            (= c \>) (do (oncdata (js-substring @buffer @section-start (- @index 2)))
                         (vreset! state TEXT)
                         (vreset! section-start (inc @index)))
            (not= c \]) (vreset! state IN-CDATA))

          (= s BEFORE-SPECIAL-S)
          (case c
            (\c \C) (vreset! state BEFORE-SCRIPT-1)
            (\t \T) (vreset! state BEFORE-STYLE-1)
            (do (vreset! state IN-TAG-NAME)
                (vswap! index dec)))

          (= s BEFORE-SPECIAL-S-END)
          (cond
            (and (= @special SPECIAL-SCRIPT) (or (= c \c) (= c \C))) (vreset! state AFTER-SCRIPT-1)
            (and (= @special SPECIAL-STYLE) (or (= c \t) (= c \T))) (vreset! state AFTER-STYLE-1)
            :else (vreset! state TEXT))

          (= s BEFORE-SCRIPT-5) (before-special-last c SPECIAL-SCRIPT)
          (= s BEFORE-STYLE-4) (before-special-last c SPECIAL-STYLE)
          (= s BEFORE-TITLE-4) (before-special-last c SPECIAL-TITLE)
          (= s AFTER-SCRIPT-5) (after-special-last c 6)
          (= s AFTER-STYLE-4) (after-special-last c 5)
          (= s AFTER-TITLE-4) (after-special-last c 5)

          :else
          (let [[upper success failure] (get char-states s)
                lower (Character/toLowerCase (char upper))]
            (if (or (= c lower) (= c upper))
              (vreset! state success)
              (do (vreset! state (or failure IN-TAG-NAME))
                  (vswap! index dec)))))
        (vswap! index inc)))
    ;; cleanup()
    (cond
      (neg? @section-start)
      (do (vreset! buffer "")
          (vreset! index 0))

      (= @state TEXT)
      (do (when (not= @section-start @index)
            (ontext (js-substr-from @buffer @section-start)))
          (vreset! buffer "")
          (vreset! index 0)
          (vreset! section-start 0))

      (= @section-start @index)
      (do (vreset! buffer "")
          (vreset! index 0)
          (vreset! section-start 0))

      :else
      (do (vreset! buffer (js-substr-from @buffer @section-start))
          (vswap! index - @section-start)
          (vreset! section-start 0)))
    ;; finish()
    (when (< @section-start @index)
      (let [d (js-substr-from @buffer @section-start)
            s @state]
        (cond
          (#{IN-CDATA AFTER-CDATA-1 AFTER-CDATA-2} s) (oncdata d)
          (#{IN-COMMENT AFTER-COMMENT-1 AFTER-COMMENT-2} s) (oncomment d)
          (#{IN-TAG-NAME BEFORE-ATTRIBUTE-NAME BEFORE-ATTRIBUTE-VALUE AFTER-ATTRIBUTE-NAME
             IN-ATTRIBUTE-NAME IN-ATTRIBUTE-VALUE-SQ IN-ATTRIBUTE-VALUE-DQ
             IN-ATTRIBUTE-VALUE-NQ IN-CLOSING-TAG-NAME} s) nil
          :else (ontext d))))
    (onend)))

(defn parse
  "htmlparser2's parseDocument(html, {decodeEntities: false}). Returns the root node."
  ^Node [^String html]
  (let [root (create-document)
        ;; domhandler
        tag-stack (ArrayList. [root])
        last-node (volatile! nil)
        add (fn [node]
              (add-node! (.get tag-stack (dec (.size tag-stack))) node)
              (vreset! last-node nil))
        h-ontext (fn [d]
                   (let [ln @last-node]
                     (if (and ln (text? ln))
                       (set-data! ln (str (data ln) d))
                       (let [node (create-text d)]
                         (add node)
                         (vreset! last-node node)))))
        h-oncomment (fn [d]
                      (let [ln @last-node]
                        (if (and ln (= :comment (node-type ln)))
                          (set-data! ln (str (data ln) d))
                          (let [node (create-comment d)]
                            (add node)
                            (vreset! last-node node))))
                      ;; oncommentend
                      (vreset! last-node nil))
        h-onclosetag (fn []
                       (vreset! last-node nil)
                       (.remove tag-stack (int (dec (.size tag-stack)))))
        h-onopentag (fn [name attrs]
                      (let [el (create-element name attrs)]
                        (add el)
                        (.add tag-stack el)))
        ;; Parser
        tagname (volatile! "")
        attribname (volatile! "")
        attribvalue (volatile! "")
        attribs (volatile! nil)
        stack (ArrayList.)
        foreign-context (ArrayList.)
        pop-foreign! #(when (pos? (.size foreign-context))
                        (.remove foreign-context (int (dec (.size foreign-context)))))
        on-open-tag-end (fn []
                          (when-some [a @attribs]
                            (h-onopentag @tagname a)
                            (vreset! attribs nil))
                          (when (void-elements @tagname)
                            (h-onclosetag))
                          (vreset! tagname ""))
        close-current-tag (fn []
                            (let [name @tagname]
                              (on-open-tag-end)
                              (when (and (pos? (.size stack))
                                         (= name (.get stack (dec (.size stack)))))
                                (h-onclosetag)
                                (.remove stack (int (dec (.size stack)))))))
        on-close-tag (fn on-close-tag [name on-open-tag-name]
                       (let [name (js-lower name)]
                         (when (or (foreign-context-elements name) (html-integration-elements name))
                           (pop-foreign!))
                         (if (and (pos? (.size stack)) (not (void-elements name)))
                           (let [pos (.lastIndexOf stack name)]
                             (cond
                               (not= pos -1)
                               (dotimes [_ (- (.size stack) pos)]
                                 (.remove stack (int (dec (.size stack))))
                                 (h-onclosetag))

                               (= name "p")
                               (do (on-open-tag-name name)
                                   (close-current-tag))))
                           (when (or (= name "br") (= name "p"))
                             (on-open-tag-name name)
                             (close-current-tag)))))
        on-open-tag-name (fn on-open-tag-name [name]
                           (let [name (js-lower name)]
                             (vreset! tagname name)
                             (when-some [closes (open-implies-close name)]
                               (loop []
                                 (when (and (pos? (.size stack))
                                            (contains? closes (.get stack (dec (.size stack)))))
                                   (on-close-tag (.get stack (dec (.size stack))) on-open-tag-name)
                                   (recur))))
                             (when-not (void-elements name)
                               (.add stack name)
                               (cond
                                 (foreign-context-elements name) (.add foreign-context true)
                                 (html-integration-elements name) (.add foreign-context false)))
                             (vreset! attribs (js-object))))
        instruction-name (fn [^String value]
                           (let [m (re-matcher #"[\t\n\x{B}\f\r \x{A0}\x{1680}\x{2000}-\x{200A}\x{2028}\x{2029}\x{202F}\x{205F}\x{3000}\x{FEFF}/]" value)
                                 name (if (.find m) (subs value 0 (.start m)) value)]
                             (js-lower name)))]
    (tokenize
     html
     {:ontext h-ontext
      :onopentagname on-open-tag-name
      :onopentagend on-open-tag-end
      :onclosetag #(on-close-tag % on-open-tag-name)
      :onselfclosingtag (fn []
                          (if (and (pos? (.size foreign-context))
                                   (.get foreign-context (dec (.size foreign-context))))
                            (close-current-tag)
                            (on-open-tag-end)))
      :onattribname #(vreset! attribname (js-lower %))
      :onattribdata #(vswap! attribvalue str %)
      :onattribend (fn [_quote]
                     (when-some [^LinkedHashMap a @attribs]
                       (when-not (.containsKey a @attribname)
                         (.put a @attribname @attribvalue)))
                     (vreset! attribname "")
                     (vreset! attribvalue ""))
      :ondeclaration (fn [value]
                       (add (create-directive (str "!" (instruction-name value)) (str "!" value))))
      :onprocessinginstruction (fn [value]
                                 (add (create-directive (str "?" (instruction-name value)) (str "?" value))))
      :oncomment h-oncomment
      :oncdata #(h-oncomment (str "[CDATA[" % "]]"))
      :onend (fn []
               (dotimes [_ (.size stack)]
                 (h-onclosetag)))})
    root))

;; ---------------------------------------------------------------------------
;; Serializing (dom-serializer, with decodeEntities false)

(def ^:private foreign-element-names {"altglyph" "altGlyph" "altglyphdef" "altGlyphDef" "altglyphitem" "altGlyphItem" "animatecolor" "animateColor" "animatemotion" "animateMotion" "animatetransform" "animateTransform" "clippath" "clipPath" "feblend" "feBlend" "fecolormatrix" "feColorMatrix" "fecomponenttransfer" "feComponentTransfer" "fecomposite" "feComposite" "feconvolvematrix" "feConvolveMatrix" "fediffuselighting" "feDiffuseLighting" "fedisplacementmap" "feDisplacementMap" "fedistantlight" "feDistantLight" "fedropshadow" "feDropShadow" "feflood" "feFlood" "fefunca" "feFuncA" "fefuncb" "feFuncB" "fefuncg" "feFuncG" "fefuncr" "feFuncR" "fegaussianblur" "feGaussianBlur" "feimage" "feImage" "femerge" "feMerge" "femergenode" "feMergeNode" "femorphology" "feMorphology" "feoffset" "feOffset" "fepointlight" "fePointLight" "fespecularlighting" "feSpecularLighting" "fespotlight" "feSpotLight" "fetile" "feTile" "feturbulence" "feTurbulence" "foreignobject" "foreignObject" "glyphref" "glyphRef" "lineargradient" "linearGradient" "radialgradient" "radialGradient" "textpath" "textPath"})

(def ^:private foreign-attribute-names {"definitionurl" "definitionURL" "attributename" "attributeName" "attributetype" "attributeType" "basefrequency" "baseFrequency" "baseprofile" "baseProfile" "calcmode" "calcMode" "clippathunits" "clipPathUnits" "diffuseconstant" "diffuseConstant" "edgemode" "edgeMode" "filterunits" "filterUnits" "glyphref" "glyphRef" "gradienttransform" "gradientTransform" "gradientunits" "gradientUnits" "kernelmatrix" "kernelMatrix" "kernelunitlength" "kernelUnitLength" "keypoints" "keyPoints" "keysplines" "keySplines" "keytimes" "keyTimes" "lengthadjust" "lengthAdjust" "limitingconeangle" "limitingConeAngle" "markerheight" "markerHeight" "markerunits" "markerUnits" "markerwidth" "markerWidth" "maskcontentunits" "maskContentUnits" "maskunits" "maskUnits" "numoctaves" "numOctaves" "pathlength" "pathLength" "patterncontentunits" "patternContentUnits" "patterntransform" "patternTransform" "patternunits" "patternUnits" "pointsatx" "pointsAtX" "pointsaty" "pointsAtY" "pointsatz" "pointsAtZ" "preservealpha" "preserveAlpha" "preserveaspectratio" "preserveAspectRatio" "primitiveunits" "primitiveUnits" "refx" "refX" "refy" "refY" "repeatcount" "repeatCount" "repeatdur" "repeatDur" "requiredextensions" "requiredExtensions" "requiredfeatures" "requiredFeatures" "specularconstant" "specularConstant" "specularexponent" "specularExponent" "spreadmethod" "spreadMethod" "startoffset" "startOffset" "stddeviation" "stdDeviation" "stitchtiles" "stitchTiles" "surfacescale" "surfaceScale" "systemlanguage" "systemLanguage" "tablevalues" "tableValues" "targetx" "targetX" "targety" "targetY" "textlength" "textLength" "viewbox" "viewBox" "viewtarget" "viewTarget" "xchannelselector" "xChannelSelector" "ychannelselector" "yChannelSelector" "zoomandpan" "zoomAndPan"})

(def ^:private foreign-mode-integration-points
  #{"mi" "mo" "mn" "ms" "mtext" "annotation-xml" "foreignObject" "desc" "title"})

(defn- format-attributes [^Node el xml-mode]
  (let [a (attribs el)]
    (when a
      (str/join " "
                (for [k (js-keys a)
                      :let [v (or (.get a k) "")
                            k (if (= xml-mode :foreign) (get foreign-attribute-names k k) k)]]
                  (if (and (not xml-mode) (= v ""))
                    k
                    (str k "=\"" (str/replace v "\"" "&quot;") "\"")))))))

(declare render-nodes)

(defn- render-tag [^Node el xml-mode ^StringBuilder sb]
  (let [xml-mode (if (= xml-mode :foreign)
                   (do
                     ;; dom-serializer renames the element as it goes.
                     (set-name! el (get foreign-element-names (node-name el) (node-name el)))
                     (if (and (parent el)
                              (foreign-mode-integration-points (node-name (parent el))))
                       false
                       xml-mode))
                   xml-mode)
        xml-mode (if (and (not xml-mode) (#{"svg" "math"} (node-name el)))
                   :foreign
                   xml-mode)
        name (node-name el)
        attrs (format-attributes el xml-mode)
        kids (children el)]
    (.append sb "<")
    (.append sb (str name))
    (when (seq attrs)
      (.append sb " ")
      (.append sb attrs))
    (if (and (zero? (.size kids)) xml-mode)
      (.append sb "/>")
      (do (.append sb ">")
          (when (pos? (.size kids))
            (render-nodes kids xml-mode sb))
          (when (or xml-mode (not (void-elements name)))
            (.append sb "</")
            (.append sb (str name))
            (.append sb ">"))))))

(defn- render-node [^Node n xml-mode ^StringBuilder sb]
  (case (node-type n)
    :root (render-nodes (children n) xml-mode sb)
    :directive (do (.append sb "<") (.append sb (str (data n))) (.append sb ">"))
    :comment (do (.append sb "<!--") (.append sb (str (data n))) (.append sb "-->"))
    (:tag :script :style) (render-tag n xml-mode sb)
    :text (.append sb (str (or (data n) "")))))

(defn- render-nodes [nodes xml-mode sb]
  (doseq [n (vec nodes)]
    (render-node n xml-mode sb)))

(defn render
  "dom-serializer's render, as cheerio's $.html() calls it for juice."
  [^Node n]
  (let [sb (StringBuilder.)]
    (render-node n false sb)
    (str sb)))

;; ---------------------------------------------------------------------------
;; DOM operations (cheerio and domutils)

(defn get-attr
  "cheerio's .attr(name) getter (getAttr) for one element."
  [n ^String name]
  (when (tag? n)
    (let [a (attribs n)]
      (cond
        (.containsKey a name)
        (if (re-matches #"(?i)autofocus|autoplay|async|checked|controls|defer|disabled|hidden|loop|multiple|open|readonly|required|scoped|selected" name)
          name
          (.get a name))

        (and (= (node-name n) "input")
             (#{"radio" "checkbox"} (.get a "type"))
             (= name "value"))
        "on"

        :else nil))))

(defn set-attr!
  "cheerio's .attr(name, value) setter for one element."
  [n name value]
  (when (tag? n)
    (.put (attribs n) name (str value))))

(defn remove-attr! [n name]
  (when (tag? n)
    (.remove (attribs n) name)))

(defn remove!
  "cheerio's .remove() for one node."
  [^Node n]
  (when-some [p (parent n)]
    (let [k (children p)
          i (.lastIndexOf k n)]
      (when (>= i 0) (.remove k (int i)))))
  (.setParent n nil))

(defn- detach! [^Node n]
  (when-some [p (parent n)]
    (let [k (children p)
          i (.indexOf k n)]
      (when (>= i 0) (.remove k (int i)))))
  (.setParent n nil))

(defn append!
  "cheerio's .append(nodes) for one element."
  [^Node el nodes]
  (when (has-children? el)
    (doseq [^Node n (vec nodes)]
      (detach! n)
      (.add (children el) n)
      (.setParent n el))))

(defn prepend!
  "cheerio's .prepend(nodes) for one element."
  [^Node el nodes]
  (when (has-children? el)
    (doseq [[i ^Node n] (map-indexed vector (vec nodes))]
      (detach! n)
      (.add (children el) (int i) n)
      (.setParent n el))))

(defn set-text!
  "cheerio's .text(str) for one element."
  [^Node el s]
  (when (has-children? el)
    (doseq [^Node c (vec (children el))]
      (.setParent c nil))
    (.clear (children el))
    (let [t (create-text s)]
      (.add (children el) t)
      (.setParent t el))))

(defn parse-fragment
  "cheerio's parse(html, options, false).children: the top-level nodes of the parsed
   HTML. They keep the parsed document as their parent, like in cheerio."
  [html]
  (vec (children (parse html))))

(defn get-text
  "domutils getText."
  [n]
  (cond
    (sequential? n) (apply str (map get-text n))
    (instance? ArrayList n) (apply str (map get-text n))
    (tag? n) (if (= "br" (node-name n)) "\n" (get-text (children n)))
    (text? n) (data n)
    :else ""))

(defn descendants-and-self
  "domutils find(test, nodes, true, Infinity), without the test: nodes and their
   descendants, in document order."
  [nodes]
  (let [acc (ArrayList.)]
    (letfn [(walk [nodes]
              (doseq [n (vec nodes)]
                (.add acc n)
                (when (and (has-children? n) (pos? (.size (children n))))
                  (walk (children n)))))]
      (walk nodes))
    (vec acc)))
