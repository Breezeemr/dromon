(ns fhir-store-xtdb2.versioned-reference-search-test
  "A reference search by Type/id also finds a version-specific reference
   (Type/id/_history/n). A versioned search value is refused with a 400:
   R4B defines none, and matching it by Type/id would hide the version."
  (:require [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [fhir-store-xtdb2.core :as core-db]
            [fhir-store.protocol :as db]))

(defn- close-store-nodes! [store]
  (doseq [[_ {:keys [node pool]}] @(:nodes store)]
    (when pool (.close pool))
    (.close node))
  (reset! (:nodes store) {}))

(def ^:private reference [:map [:reference :string]])

(def ^:private encounter-schema
  (m/schema [:map {:resourceType "Encounter"}
             [:resourceType :string]
             [:status :string]
             [:subject {:optional true} reference]
             [:basedOn {:optional true} [:sequential reference]]
             [:hospitalization {:optional true} [:map [:origin reference]]]
             [:participant {:optional true} [:sequential [:map [:individual reference]]]]]))

(def ^:private registry
  {"subject" {:type "reference" :target ["Patient"]
              :columns [{:col "subject" :fhir-type "Reference" :array? false}]}
   "based-on" {:type "reference" :target ["ServiceRequest"]
               :columns [{:col "basedOn" :fhir-type "Reference" :array? true}]}
   "origin" {:type "reference" :target ["Location"]
             :columns [{:col "hospitalization" :fhir-type "BackboneElement" :array? false
                        :sub-col "origin" :sub-fhir-type "Reference" :sub-array? false}]}
   "practitioner" {:type "reference" :target ["Practitioner"]
                   :columns [{:col "participant" :fhir-type "BackboneElement" :array? true
                              :sub-col "individual" :sub-fhir-type "Reference" :sub-array? false}]}})

(defn- encounter [id ref-of]
  {:resourceType "Encounter"
   :status "finished"
   :subject {:reference (ref-of "Patient")}
   :basedOn [{:reference "ServiceRequest/other"} {:reference (ref-of "ServiceRequest")}]
   :hospitalization {:origin {:reference (ref-of "Location")}}
   :participant [{:individual {:reference (ref-of "Practitioner")}}]})

(deftest a-reference-search-matches-every-version
  (let [store (core-db/create-xtdb-store {:resource/schemas [encounter-schema]})
        tenant "versioned-refs"
        found (fn [param value]
                (set (map :id (db/search store tenant :Encounter {param value} registry))))]
    (try
      (db/create-resource store tenant :Encounter "versioned" (encounter "versioned" #(str % "/x1/_history/3")))
      (db/create-resource store tenant :Encounter "plain" (encounter "plain" #(str % "/x1")))
      (db/create-resource store tenant :Encounter "longer-id" (encounter "longer-id" #(str % "/x10/_history/3")))
      (doseq [[param type] [["subject" "Patient"] ["based-on" "ServiceRequest"]
                            ["origin" "Location"] ["practitioner" "Practitioner"]]]
        (testing param
          (is (= #{"versioned" "plain"} (found param (str type "/x1"))) "by Type/id")
          (is (= #{"versioned" "plain"} (found param "x1")) "by bare id")
          (doseq [value [(str type "/x1/_history/3") (str "x1," type "/x1/_history/9")]]
            (is (= 400 (try (found param value) nil
                            (catch clojure.lang.ExceptionInfo e (:fhir/status (ex-data e)))))
                (str "a versioned value is refused: " value)))
          (is (= #{"longer-id"} (found param (str type "/x10"))) "an id is not a prefix of another")))
      (is (= {:reference "Patient/x1/_history/3"}
             (:subject (db/read-resource store tenant :Encounter "versioned")))
          "the reference reads back as written")
      (finally
        (close-store-nodes! store)))))
