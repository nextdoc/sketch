(ns io.nextdoc.sketch.sync
  (:require [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [rewrite-clj.node :as node]
            [rewrite-clj.zip :as z]))

(defn rewrite-root
  [file-name]
  (let [f (io/file file-name)]
    (when-not (.exists f)
      (throw (ex-info "file not found" {:name file-name})))
    (-> f
        slurp
        z/of-string)))

(defn- split-gap [start gap]
  ;; Only inspect trivia between forms, not text inside a schema. An inline
  ;; comment follows its value; a comment on a separate line precedes its key.
  (let [inline (when (pos? start) (re-find #"^[ \t,]*;[^\n]*" gap))
        remaining (subs gap (count inline))
        space (re-find #"^[\s,]*" remaining)]
    {:inline inline :space space :leading (subs remaining (count space))}))

(defn- registry-layout [map-zloc]
  (let [nodes (vec (node/children (z/node map-zloc)))
        text (fn [i j] (apply str (map node/string (subvec nodes i j))))
        positions (keep-indexed #(when-not (node/printable-only? %2) %1) nodes)
        pairs (partition 2 positions)
        gaps (mapv (fn [start end] (split-gap start (text start end)))
                   (cons 0 (map (comp inc second) pairs))
                   (concat (map first pairs) [(count nodes)]))]
    (when (odd? (count positions))
      (throw (ex-info "missing value in generated registry" {})))
    {:head    (if (seq pairs) (:space (first gaps)) (text 0 (count nodes)))
     :entries (mapv (fn [i [k v] before after]
                      {:key (node/sexpr (nodes k))
                       :space (when (pos? i) (:space before))
                       :text (str (:leading before) (text k (inc v)) (:inline after))
                       :inline? (some? (:inline after))})
                    (range) pairs gaps (rest gaps))
     :tail    (if (seq pairs) (str (:space (peek gaps)) (:leading (peek gaps))) "")}))

(defn- update-registry [map-zloc additions]
  (when-not (z/map? map-zloc)
    (throw (ex-info "must start at registry map location" {:loc (z/string map-zloc)})))
  (let [{:keys [head entries tail]} (registry-layout map-zloc)
        new-entries (for [[k v] additions] {:key k :text (str (pr-str k) " " (pr-str v))})
        ordered (vec (sort-by :key (concat entries new-entries)))
        separator (or (some-> entries second :space not-empty)
                      (re-find #"\n[ \t]*$" head)
                      "\n ")
        gap (fn [i] (if (zero? i) head (or (not-empty (:space (ordered i))) separator)))
        render (fn [i {:keys [text inline?]}]
                 (let [after (if (= (inc i) (count ordered)) tail (gap (inc i)))]
                   (str (gap i) text (when (and inline? (not (str/includes? after "\n"))) "\n"))))]
    (if (= entries ordered)
      map-zloc
      (let [source (str "{" (apply str (map-indexed render ordered)) tail "}")]
        (z/replace map-zloc (z/node (z/of-string source)))))))

(defn insert-sorted-registry-schema
  "Insert a key-value pair into a registry in keyword order."
  [map-zloc k v]
  (update-registry map-zloc {k v}))

(defn sort-registry
  "Sort registry entries without reformatting the schemas."
  [map-zloc]
  (update-registry map-zloc {}))

(defn registry-form-loc
  "starting anywhere inside a registry map, nav back up to the registry map location"
  [zloc]
  (some-> zloc (z/find z/up z/map?)))

(defn- generated-def [root]
  ;; Search top-level forms only. A reference to generated, or a definition
  ;; inside a comment form, is not the registry.
  (z/find root #(and (z/list? %)
                     (= 'def (some-> % z/down z/sexpr))
                     (= 'generated (some-> % z/down z/right z/sexpr)))))

(defn- add-generated-def [root]
  (let [ns-form (z/find root #(and (z/list? %) (= 'ns (some-> % z/down z/sexpr))))
        next-form (if ns-form (z/right ns-form) root)]
    (if (and next-form (not= :forms (z/tag next-form)))
      (-> next-form
          (z/insert-left* (node/coerce '(def generated {})))
          (z/insert-left* (node/newlines 2))
          z/left)
      (let [s (z/root-string root)]
        (-> (str s (when (seq s) "\n") "(def generated {})\n")
            z/of-string z/rightmost)))))

(defn- registry-map [generated]
  (let [sym (-> generated z/down z/right)
        value (z/right sym)]
    (cond
      (nil? value) (-> sym (z/insert-right {}) z/right)
      (= "nil" (z/string value)) (z/replace value {})
      :else (z/rightmost value))))

(defn sync-model
  "Return the updated registry source and added keys, or nil when already in sync.
   Throw if the registry contains unexpected keys."
  [{:keys [file-name keys-required]}]
  (let [f (io/file file-name)
        source (if (.exists f) (slurp f) "(ns to-do)\n")
        root (z/of-string source)
        generated (or (generated-def root) (add-generated-def root))
        registry (registry-map generated)]
    (when-not (z/map? registry)
      (throw (ex-info "generated must be a map" {:name file-name})))
    (let [existing (set (keys (z/sexpr registry)))
          adds (set/difference keys-required existing)]
      (when-let [invalid (seq (set/difference existing keys-required))]
        (throw (ex-info "extra keys found in generated registry" {:invalid invalid})))
      (let [result (update-registry registry (zipmap adds (repeat [:map])))
            updated (z/root-string result)]
        (when (not= updated (z/root-string root))
          {:adds adds
           :source (if (str/includes? source "\r\n")
                     (str/replace updated "\n" "\r\n")
                     updated)})))))
