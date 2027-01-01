(ns io.nextdoc.sketch.sync-test
  (:require [clojure.string :as str]
            [clojure.test :refer :all]
            [io.nextdoc.sketch.sync :as sync]
            [io.nextdoc.sketch.watcher :as watcher]
            [rewrite-clj.zip :as z]))

(defn- with-registry [source f]
  (let [file (java.io.File/createTempFile "sketch-registry" ".cljc")]
    (try
      (if source (spit file source) (.delete file))
      (f (.getPath file))
      (finally (.delete file)))))

(deftest bootstrap-registry
  (doseq [source [nil "" "; a comment" "(ns example)" "(def generated {})"
                  "(def generated)" "(def generated nil)"
                  "(ns example)\n(def other 'generated)\n(defn registry [] generated)"]]
    (testing (pr-str source)
      (with-registry source
        (fn [file]
          (let [opts {:file-name file :keys-required #{:z/a :a/z}}
                {:keys [adds source]} (sync/sync-model opts)]
            (is (= (:keys-required opts) adds))
            (is (= 1 (count (re-seq #"\(def generated" source))))
            (is (< (str/index-of source ":a/z") (str/index-of source ":z/a")))
            (spit file source)
            (is (nil? (sync/sync-model opts)))))))))

(deftest bootstrap-without-required-keys
  (with-registry "(ns example) ; keep this\n\n(defn registry [] generated)\n"
    (fn [file]
      (is (= {:adds #{}
              :source "(ns example) ; keep this\n\n(def generated {})\n\n(defn registry [] generated)\n"}
             (sync/sync-model {:file-name file :keys-required #{}}))))))

(deftest keep-comments-in-an-empty-registry
  (with-registry "(def generated {;; schemas\n     })"
    (fn [file]
      (is (= "(def generated {;; schemas\n     :a [:map]\n     :b [:map]})"
             (:source (sync/sync-model {:file-name file :keys-required #{:b :a}})))))))

(deftest leave-custom-registry-alone
  (with-registry "(def generated (build-registry))"
    (fn [file]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"generated must be a map"
                            (sync/sync-model {:file-name file :keys-required #{:a}}))))))

(deftest sync-preserves-source
  (let [source (str "(ns example)\r\n(comment (def generated {}))\r\n"
                    "(def ^:private generated\r\n"
                    "  {:a/key    [:map] ; first\r\n"
                    "   ;; keep with z\r\n"
                    "   :z/key\t[:map\r\n             [:k :int]]})\r\n"
                    "(defn registry [] generated)\r\n")]
    (with-registry source
      (fn [file]
        (let [opts {:file-name file :keys-required #{:a/key :z/key}}]
          (is (nil? (sync/sync-model opts)))
          (is (= (str/replace source ";; keep with z" ":m/key [:map]\r\n   ;; keep with z")
                 (:source (sync/sync-model (update opts :keys-required conj :m/key)))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"extra keys"
                                (sync/sync-model (assoc opts :keys-required #{}))))
          (is (= source (slurp file))))))))

(deftest sort-preserves-entries
  (let [source "{:z  [:map] ; z\n ;; a\n :a\t[:int]\n}"
        sorted (sync/sort-registry (z/of-string source))]
    (is (= "{;; a\n :a\t[:int]\n :z  [:map] ; z\n}" (z/root-string sorted)))
    (is (= (z/root-string sorted) (z/root-string (sync/sort-registry sorted))))))

(deftest watcher-creates-a-registry-once
  (with-registry nil
    (fn [file]
      (let [generate #(watcher/generate! "mobile_weather_app/weather-model.edn" file)]
        (generate)
        (is (str/includes? (slurp file) ":aws-lambda/ddb"))
        (let [target (java.io.File. file)]
          (is (.setLastModified target 1000000000000))
          (let [before (.lastModified target)]
            (generate)
            (is (= before (.lastModified target)) "unchanged registry was not written")))))))
