(ns mobile-weather-app.export-schemas
  (:require [aero.core :as aero]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [io.nextdoc.sketch.core :as sketch]
            [malli.core :as m]
            [malli.json-schema :as mjs]
            [malli.util :as mu]
            [mobile-weather-app.weather-registry :as weather]))

(defn- camel [k]
  (str/replace (name k) #"-(\w)" (comp str/upper-case second)))

(defn- camel-keys [schema]
  (walk/postwalk
    (fn [node]
      (if (and (map? node) (map? (:properties node)))
        (cond-> (update node :properties update-keys camel)
          (:required node) (update :required #(mapv camel %)))
        node))
    schema))

(defn- export [k]
  (-> (m/schema k {:registry (weather/registry)})
      (m/deref-recursive)
      (mu/closed-schema)
      (mjs/transform)
      (camel-keys)))

(defn- flows [model]
  (let [ports (sketch/port-lookup model)
        actor (fn [port] (str/join "-" (map name (ports (:id port)))))]
    (for [{:keys [from to] :as flow} (:data-flow model)]
      (assoc (select-keys flow [:request :event]) :from (actor from) :to (actor to)))))

(defn weather-model []
  (let [model (aero/read-config (io/resource "mobile_weather_app/weather-model.edn"))
        schemas (into (sorted-map)
                      (for [k (keys weather/generated)]
                        [(subs (str k) 1) (export k)]))
        stores (into (sorted-map)
                     (for [[location {:keys [actors state]}] (:locations model)
                           actor (keys actors)]
                       [(str (name location) "-" (name actor)) (sort (keys state))]))]
    {:flows (flows model) :stores stores :schemas schemas}))

(defn -main [& _]
  (spit "examples/mobile_weather_app/schemas.json"
        (str (json/write-str (weather-model) :escape-slash false :indent true) "\n")
        :encoding "UTF-8"))
