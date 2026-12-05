(ns server.handlers-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [fhir-store.mock.core :as mock]
            [fhir-store.protocol :as db]
            [server.compartment :as compartment]
            [server.handlers :as handlers]
            [server.middleware :as middleware]
            [jsonista.core :as json]
            [clojure.string]))

(def ^:private tenant "default")
(def ^:private resource-type "Patient")

(defn- make-store []
  (mock/create-mock-store {}))

(def ^:private search-registry
  "The slice of Patient's enriched search registry these tests search on.
   Routing always injects a registry (`server.core/capability-schema->server-schema`
   builds one for every routed type), and the search handlers reject any
   parameter it does not declare, so the tests supply one too."
  {"identifier" {:type "token" :columns [{:col "identifier" :array? true
                                          :sub-col "value"}]}
   "name"       {:type "string" :columns [{:col "name" :array? true
                                           :sub-col "family"}]}})

(defn- base-request
  "Build a minimal request map that the handlers expect."
  [store & {:keys [id vid params body form-params headers registry]
            :or   {params {} headers {} registry search-registry}}]
  (cond-> {:fhir/store         store
           :fhir/resource-type resource-type
           :fhir/search-registry registry
           :path-params        {:tenant-id tenant}
           :query-params       params
           :headers            headers}
    id          (assoc-in [:path-params :id] id)
    vid         (assoc-in [:path-params :vid] vid)
    body        (assoc-in [:parameters :body] body)
    form-params (assoc :form-params form-params)))

(defn- create-patient!
  "Helper: create a Patient via the handler and return the response."
  [store & {:keys [body] :or {body {:resourceType "Patient" :name [{:family "Test"}]}}}]
  (handlers/create-resource (base-request store :body body)))

;; ---------------------------------------------------------------------------
;; read-resource
;; ---------------------------------------------------------------------------

(deftest read-existing-resource-returns-200
  (let [store  (make-store)
        create (create-patient! store)
        id     (get-in create [:body :id])
        resp   (handlers/read-resource (base-request store :id id))]
    (is (= 200 (:status resp)))
    (is (= id (get-in resp [:body :id])))))

(deftest read-missing-resource-returns-404
  (let [store (make-store)
        resp  (handlers/read-resource (base-request store :id "nonexistent"))]
    (is (= 404 (:status resp)))
    (is (= "OperationOutcome" (get-in resp [:body :resourceType])))))

;; ---------------------------------------------------------------------------
;; vread-resource
;; ---------------------------------------------------------------------------

(deftest vread-existing-version-returns-200
  (let [store  (make-store)
        create (create-patient! store)
        id     (get-in create [:body :id])
        vid    (get-in create [:body :meta :versionId])
        resp   (handlers/vread-resource (base-request store :id id :vid vid))]
    (is (= 200 (:status resp)))
    (is (= vid (get-in resp [:body :meta :versionId])))))

(deftest vread-missing-version-returns-404
  (let [store  (make-store)
        create (create-patient! store)
        id     (get-in create [:body :id])
        resp   (handlers/vread-resource (base-request store :id id :vid "999"))]
    (is (= 404 (:status resp)))
    (is (= "OperationOutcome" (get-in resp [:body :resourceType])))))

;; ---------------------------------------------------------------------------
;; create-resource
;; ---------------------------------------------------------------------------

(deftest create-returns-201-with-location
  (let [store (make-store)
        resp  (create-patient! store)]
    (is (= 201 (:status resp)))
    (is (some? (get-in resp [:headers "Location"])))
    (is (clojure.string/includes? (get-in resp [:headers "Location"]) "/_history/"))
    (is (= "Patient" (get-in resp [:body :resourceType])))))

;; ---------------------------------------------------------------------------
;; update-resource
;; ---------------------------------------------------------------------------

(deftest update-existing-returns-200
  (let [store  (make-store)
        create (create-patient! store)
        id     (get-in create [:body :id])
        resp   (handlers/update-resource
                 (base-request store
                               :id id
                               :body {:resourceType "Patient"
                                      :id id
                                      :gender "female"}))]
    (is (= 200 (:status resp)))
    (is (= "female" (get-in resp [:body :gender])))))

(deftest update-id-mismatch-returns-400
  (let [store  (make-store)
        create (create-patient! store)
        id     (get-in create [:body :id])
        resp   (handlers/update-resource
                 (base-request store
                               :id id
                               :body {:resourceType "Patient"
                                      :id "wrong-id"
                                      :gender "male"}))]
    (is (= 400 (:status resp)))
    (is (= "OperationOutcome" (get-in resp [:body :resourceType])))))

;; ---------------------------------------------------------------------------
;; delete-resource
;; ---------------------------------------------------------------------------

(deftest delete-returns-204
  (let [store  (make-store)
        create (create-patient! store)
        id     (get-in create [:body :id])
        resp   (handlers/delete-resource (base-request store :id id))]
    (is (= 204 (:status resp)))
    (is (nil? (:body resp)))))

(deftest delete-then-read-returns-410
  (let [store  (make-store)
        create (create-patient! store)
        id     (get-in create [:body :id])]
    (handlers/delete-resource (base-request store :id id))
    (let [resp (handlers/read-resource (base-request store :id id))]
      (is (= 410 (:status resp)))
      (is (= "OperationOutcome" (get-in resp [:body :resourceType]))))))

;; ---------------------------------------------------------------------------
;; search-type
;; ---------------------------------------------------------------------------

(deftest search-type-returns-bundle
  (let [store (make-store)]
    (create-patient! store)
    (create-patient! store :body {:resourceType "Patient" :name [{:family "Other"}]})
    (let [resp (handlers/search-type (base-request store))]
      (is (= 200 (:status resp)))
      (is (= "Bundle" (get-in resp [:body :resourceType])))
      (is (= "searchset" (get-in resp [:body :type])))
      (is (= 2 (count (get-in resp [:body :entry])))))))

(deftest search-type-count-zero-returns-total-only
  (let [store (make-store)]
    (create-patient! store)
    (create-patient! store :body {:resourceType "Patient" :name [{:family "Other"}]})
    (let [resp (handlers/search-type (base-request store :params {"_count" "0"}))]
      (is (= 200 (:status resp)))
      (is (= "Bundle" (get-in resp [:body :resourceType])))
      (is (= 2 (get-in resp [:body :total])))
      (is (nil? (get-in resp [:body :entry]))))))

(deftest search-type-negative-skip-returns-400
  (let [store (make-store)
        resp  (handlers/search-type (base-request store :params {"_skip" "-1"}))]
    (is (= 400 (:status resp)))
    (is (= "OperationOutcome" (get-in resp [:body :resourceType])))))

(deftest response-urls-follow-the-path-the-client-used
  ;; A host that mounts the server under a prefix strips it before routing and
  ;; leaves it in `:context`; one that answers a type from another tenant's
  ;; store rewrites `:path-params :tenant-id` after routing. Neither is an
  ;; address the client can reach, so neither may leak into a URL.
  (let [store   (make-store)
        hosted  (fn [request]
                  (assoc request
                         :context "/realm"
                         :reitit.core/match {:path-params {:tenant-id "dev"}}))
        created (handlers/create-resource
                 (hosted (base-request store :body {:resourceType "Patient" :name [{:family "Test"}]})))]
    (create-patient! store :body {:resourceType "Patient" :name [{:family "Other"}]})
    (is (clojure.string/starts-with? (get-in created [:headers "Location"]) "/realm/dev/fhir/Patient/"))
    (let [resp  (handlers/search-type (hosted (base-request store :params {"_count" "1"})))
          links (into {} (map (juxt :relation :url)) (get-in resp [:body :link]))]
      (is (= "/realm/dev/fhir/Patient?_count=1&_skip=0" (get links "self")))
      (is (= "/realm/dev/fhir/Patient?_count=1&_skip=1" (get links "next")))
      (is (every? #(clojure.string/starts-with? (:fullUrl %) "/realm/dev/fhir/Patient/")
                  (get-in resp [:body :entry]))))))

;; ---------------------------------------------------------------------------
;; history-instance
;; ---------------------------------------------------------------------------

;; ---------------------------------------------------------------------------
;; conditional create (If-None-Exist)
;; ---------------------------------------------------------------------------

(deftest conditional-create-serializes-concurrent-requests
  (testing "N concurrent POSTs with the same If-None-Exist produce exactly one 201"
    (let [store (make-store)
          n 20
          body  {:resourceType "Patient"
                 :identifier [{:value "abc"}]
                 :name [{:family "Concurrent"}]}
          start (java.util.concurrent.CountDownLatch. 1)
          tasks (repeatedly n
                  (fn []
                    (fn []
                      (.await start)
                      (handlers/create-resource
                        (base-request store
                                      :body body
                                      :headers {"if-none-exist" "identifier=abc"})))))
          pool  (java.util.concurrent.Executors/newFixedThreadPool n)
          futures (mapv #(.submit pool ^Callable %) tasks)]
      (.countDown start)
      (let [responses (mapv #(.get ^java.util.concurrent.Future %) futures)
            statuses  (mapv :status responses)
            n-201 (count (filter #{201} statuses))
            n-200 (count (filter #{200} statuses))]
        (.shutdown pool)
        (is (= 1 n-201) (str "expected exactly one 201, got statuses: " statuses))
        (is (= (dec n) n-200) (str "expected " (dec n) " 200s, got statuses: " statuses))
        (is (= n (+ n-201 n-200)))
        ;; Confirm the store actually holds a single Patient with identifier=abc.
        (let [search-resp (handlers/search-type
                            (base-request store :params {"identifier" "abc"}))]
          (is (= 1 (count (get-in search-resp [:body :entry])))))))))

(deftest history-instance-returns-bundle-with-entries
  (let [store  (make-store)
        create (create-patient! store)
        id     (get-in create [:body :id])]
    ;; Create a second version via update
    (handlers/update-resource
      (base-request store
                    :id id
                    :body {:resourceType "Patient" :id id :gender "male"}))
    (let [resp (handlers/history-instance (base-request store :id id))]
      (is (= 200 (:status resp)))
      (is (= "Bundle" (get-in resp [:body :resourceType])))
      (is (= "history" (get-in resp [:body :type])))
      (is (= 2 (get-in resp [:body :total])))
      (is (= 2 (count (get-in resp [:body :entry])))))))

;; ---------------------------------------------------------------------------
;; _since on instance, type and system history
;; ---------------------------------------------------------------------------

(def ^:private mixed-precision-versions
  "One Patient's versions, newest first, with meta.lastUpdated written at the
   precisions stores emit: whole seconds, millis, and micros with the trailing
   zero trimmed (.06645) or kept (.066460). As strings these do not sort in
   time order, because '.' and the digits sort before 'Z'."
  (mapv (fn [[vid lu]]
          {:resourceType "Patient" :id "p1" :meta {:versionId vid :lastUpdated lu}})
        [["6" "2026-10-01T13:44:27.1Z"]
         ["5" "2026-10-01T13:44:26.066460Z"]
         ["4" "2026-10-01T13:44:26.06645Z"]
         ["3" "2026-10-01T13:44:26.066Z"]
         ["2" "2026-10-01T13:44:26Z"]
         ["1" "2026-10-01T13:44:25Z"]]))

(defn- history-stub-store
  "A store answering instance history with `versions`, and type history with
   `versions` re-typed to the requested type while recording the params it was
   handed in `received`. Like the Datomic and mock stores, it does not apply
   `_since` itself."
  [versions received]
  (reify db/IFHIRStore
    (history [_ _tenant _rt _id] versions)
    (history-type [_ _tenant rt params]
      (swap! received conj params)
      (mapv #(assoc % :resourceType (name rt)) versions))))

(defn- version-ids [resp]
  (mapv #(get-in % [:resource :meta :versionId]) (get-in resp [:body :entry])))

(deftest history-instance-since-compares-instants-not-strings
  (let [store (history-stub-store mixed-precision-versions (atom []))
        since (fn [v]
                (let [resp (handlers/history-instance
                            (base-request store :id "p1" :params {"_since" v}))]
                  (is (= 200 (:status resp)) v)
                  (version-ids resp)))]
    (testing "whole seconds: the version at _since is kept, and so are the later fractional ones"
      (is (= ["6" "5" "4" "3" "2"] (since "2026-10-01T13:44:26Z"))))
    (testing "millis: the whole-second version just before it is dropped"
      (is (= ["6" "5" "4" "3"] (since "2026-10-01T13:44:26.066Z"))))
    (testing "micros name the same instant with the trailing zero trimmed or kept"
      (is (= ["6" "5" "4"] (since "2026-10-01T13:44:26.06645Z")))
      (is (= ["6" "5" "4"] (since "2026-10-01T13:44:26.066450Z"))))
    (testing "an offset is another spelling of the same instant"
      (is (= ["6" "5" "4" "3" "2"] (since "2026-10-01T09:44:26-04:00")))
      (is (= ["6" "5" "4"] (since "2026-10-01T15:44:26.06645+02:00"))))
    (testing "a date starts at UTC midnight"
      (is (= ["6" "5" "4" "3" "2" "1"] (since "2026-10-01")))
      (is (= [] (since "2026-10-02"))))
    (testing "a blank _since is absent"
      (is (= ["6" "5" "4" "3" "2" "1"] (since ""))))
    (testing "the keyword spelling is read too"
      (is (= ["6" "5" "4"]
             (version-ids (handlers/history-instance
                           (base-request store :id "p1"
                                         :params {:_since "2026-10-01T13:44:26.06645Z"}))))))))

(deftest history-instance-since-pages-over-the-kept-versions
  (let [store (history-stub-store mixed-precision-versions (atom []))
        resp  (handlers/history-instance
               (base-request store :id "p1"
                             :params {"_since" "2026-10-01T09:44:26.066-04:00" "_count" "2"}))
        links (into {} (map (juxt :relation :url)) (get-in resp [:body :link]))]
    (is (= 4 (get-in resp [:body :total])))
    (is (= ["6" "5"] (version-ids resp)))
    (testing "paging links keep the filter, as the instant it was read as"
      (is (= "/default/fhir/Patient/p1/_history?_count=2&_skip=2&_since=2026-10-01T13:44:26.066Z"
             (get links "next")))
      (is (= "/default/fhir/Patient/p1/_history?_count=2&_skip=0&_since=2026-10-01T13:44:26.066Z"
             (get links "self"))))))

(defn- numbered-versions
  "`n` versions of Patient p1, newest first."
  [n]
  (mapv (fn [v] {:resourceType "Patient" :id "p1"
                 :meta {:versionId (str v)
                        :lastUpdated (str (.plusSeconds (java.time.Instant/parse "2026-10-01T13:00:00Z") v))}})
        (range n 0 -1)))

(defn- links-of [resp]
  (into {} (map (juxt :relation :url)) (get-in resp [:body :link])))

(deftest history-instance-caps-count
  (let [store (history-stub-store (numbered-versions 45) (atom []))]
    (testing "a _count above the cap is answered with a page of the cap, and a next link"
      (let [resp (handlers/history-instance
                  (base-request store :id "p1" :params {"_count" "1000"}))]
        (is (= 20 handlers/history-max-count))
        (is (= 45 (get-in resp [:body :total])))
        (is (= (mapv str (range 45 25 -1)) (version-ids resp)))
        (is (= "/default/fhir/Patient/p1/_history?_count=20&_skip=20"
               (get (links-of resp) "next")))))
    (testing "an absent _count pages at the cap"
      (is (= 20 (count (version-ids (handlers/history-instance
                                     (base-request store :id "p1")))))))
    (testing "the last page has no next link"
      (let [resp (handlers/history-instance
                  (base-request store :id "p1" :params {"_count" "1000" "_skip" "40"}))]
        (is (= ["5" "4" "3" "2" "1"] (version-ids resp)))
        (is (nil? (get (links-of resp) "next")))))
    (testing "_count=0 answers the total with no next link"
      (let [resp (handlers/history-instance
                  (base-request store :id "p1" :params {"_count" "0"}))]
        (is (= 45 (get-in resp [:body :total])))
        (is (= [] (version-ids resp)))
        (is (nil? (get (links-of resp) "next")))))))

(deftest history-instance-reads-one-page-from-a-paging-store
  (let [asked (atom [])
        store (reify
                db/IFHIRStore
                (history [_ _ _ _]
                  (throw (ex-info "history must not be read when a page is answered" {})))
                db/IHistoryPageStore
                (history-page [_ _ _ _ opts]
                  (swap! asked conj opts)
                  {:total 300
                   :versions (->> (numbered-versions 300) (drop (:skip opts))
                                  (take (:count opts)) vec)}))
        resp  (handlers/history-instance
               (base-request store :id "p1"
                             :params {"_count" "1000" "_skip" "20"
                                      "_since" "2026-10-01T00:00:00Z"}))]
    (is (= [{:since (java.time.Instant/parse "2026-10-01T00:00:00Z") :skip 20 :count 20}]
           @asked))
    (is (= 300 (get-in resp [:body :total])))
    (is (= (mapv str (range 280 260 -1)) (version-ids resp)))
    (is (= "/default/fhir/Patient/p1/_history?_count=20&_skip=40&_since=2026-10-01T00:00:00Z"
           (get (links-of resp) "next")))))

(deftest history-instance-falls-back-when-the-store-declines-a-page
  (let [store (reify
                db/IFHIRStore
                (history [_ _ _ _] (numbered-versions 3))
                db/IHistoryPageStore
                (history-page [_ _ _ _ _] nil))]
    (is (= ["3" "2" "1"] (version-ids (handlers/history-instance
                                        (base-request store :id "p1")))))))

(deftest history-instance-since-reads-instant-last-updated
  (testing "the mock store stamps lastUpdated as an Instant, not a string"
    (let [store  (make-store)
          id     (get-in (create-patient! store) [:body :id])
          _      (handlers/update-resource
                  (base-request store :id id :body {:resourceType "Patient" :id id :gender "male"}))
          v2     (->> (db/history store tenant :Patient id)
                      (filter #(= "2" (get-in % [:meta :versionId])))
                      first)
          ^java.time.Instant t2 (get-in v2 [:meta :lastUpdated])
          since  (fn [v] (set (version-ids (handlers/history-instance
                                            (base-request store :id id :params {"_since" v})))))]
      (is (instance? java.time.Instant t2))
      (is (= #{"2"} (since (str t2))))
      (is (= #{} (since (str (.plusNanos t2 1000))))))))

(deftest history-since-unparseable-is-400
  (let [store    (history-stub-store mixed-precision-versions (atom []))
        handlers {"instance" #(handlers/history-instance (base-request store :id "p1" :params %))
                  "type"     #(handlers/history-type (base-request store :params %))
                  "system"   #(handlers/system-history
                               (assoc (base-request store :params %)
                                      :fhir/all-registries {"Patient" {}}))}]
    (doseq [[level handler] handlers
            bad ["yesterday"
                 "2026-10-01T13:44:26"
                 "2026-02-30T00:00:00Z"
                 "2026-10-01T25:00:00Z"]]
      (testing (str level " history, _since=" bad)
        (let [resp (handler {"_since" bad})]
          (is (= 400 (:status resp)))
          (is (= "OperationOutcome" (get-in resp [:body :resourceType])))
          (is (= "invalid" (get-in resp [:body :issue 0 :code])))
          (is (clojure.string/includes? (get-in resp [:body :issue 0 :diagnostics]) "_since")))))))

(deftest history-type-since-compares-instants
  (let [received (atom [])
        store    (history-stub-store mixed-precision-versions received)
        resp     (handlers/history-type
                  (base-request store :params {"_since" "2026-10-01T09:44:26.066-04:00"}))]
    (is (= 200 (:status resp)))
    (is (= ["6" "5" "4" "3"] (version-ids resp)))
    (is (= 4 (get-in resp [:body :total])))
    (testing "the store is handed the parsed instant, so one rule reads _since"
      (is (= (java.time.Instant/parse "2026-10-01T13:44:26.066Z")
             (get (first @received) "_since"))))
    (testing "no _since leaves every version and hands the store none"
      (reset! received [])
      (is (= ["6" "5" "4" "3" "2" "1"]
             (version-ids (handlers/history-type (base-request store)))))
      (is (not (contains? (first @received) "_since"))))))

(deftest system-history-since-compares-instants
  (let [received (atom [])
        store    (history-stub-store mixed-precision-versions received)
        resp     (handlers/system-history
                  (assoc (base-request store :params {"_since" "2026-10-01T13:44:26.06645Z"})
                         :fhir/all-registries {"Patient" {} "Observation" {}}))]
    (is (= 200 (:status resp)))
    (is (= 6 (get-in resp [:body :total])))
    (is (= {"Patient" ["6" "5" "4"] "Observation" ["6" "5" "4"]}
           (update-vals (group-by #(get-in % [:resource :resourceType]) (get-in resp [:body :entry]))
                        #(mapv (fn [e] (get-in e [:resource :meta :versionId])) %))))
    (is (every? #(= (java.time.Instant/parse "2026-10-01T13:44:26.06645Z") (get % "_since"))
                @received))))

;; GET /[type]/_history and GET /_history page as instance history does.

(deftest history-type-caps-count
  (let [store (history-stub-store (numbered-versions 45) (atom []))]
    (testing "a _count above the cap is answered with a page of the cap, and a next link"
      (let [resp (handlers/history-type (base-request store :params {"_count" "1000"}))]
        (is (= 45 (get-in resp [:body :total])))
        (is (= (mapv str (range 45 25 -1)) (version-ids resp)))
        (is (= "/default/fhir/Patient/_history?_count=20&_skip=20"
               (get (links-of resp) "next")))))
    (testing "an absent _count pages at the cap"
      (is (= 20 (count (version-ids (handlers/history-type (base-request store)))))))
    (testing "the last page has no next link and links back"
      (let [resp (handlers/history-type
                  (base-request store :params {"_count" "20" "_skip" "40"}))]
        (is (= ["5" "4" "3" "2" "1"] (version-ids resp)))
        (is (nil? (get (links-of resp) "next")))
        (is (= "/default/fhir/Patient/_history?_count=20&_skip=20"
               (get (links-of resp) "previous")))))
    (testing "a bad _count is a 400"
      (is (= 400 (:status (handlers/history-type
                           (base-request store :params {"_count" "-1"}))))))))

(deftest history-type-reads-one-page-from-a-paging-store
  (let [asked (atom [])
        store (reify
                db/IFHIRStore
                (history-type [_ _ _ _]
                  (throw (ex-info "history-type must not be read when a page is answered" {})))
                db/IHistoryTypePageStore
                (history-type-page [_ _ rt opts]
                  (swap! asked conj [rt opts])
                  {:total 300
                   :versions (->> (numbered-versions 300) (drop (:skip opts))
                                  (take (:count opts)) vec)}))
        resp  (handlers/history-type
               (base-request store :params {"_count" "500" "_skip" "40"
                                            "_since" "2026-10-01T00:00:00Z"}))]
    (is (= [[:Patient {:since (java.time.Instant/parse "2026-10-01T00:00:00Z") :skip 40 :count 20}]]
           @asked))
    (is (= 300 (get-in resp [:body :total])))
    (is (= (mapv str (range 260 240 -1)) (version-ids resp)))
    (is (= "/default/fhir/Patient/_history?_count=20&_skip=60&_since=2026-10-01T00:00:00Z"
           (get (links-of resp) "next")))))

(deftest history-type-falls-back-when-the-store-declines-a-page
  (let [store (reify
                db/IFHIRStore
                (history-type [_ _ _ _] (numbered-versions 3))
                db/IHistoryTypePageStore
                (history-type-page [_ _ _ _] nil))]
    (is (= ["3" "2" "1"] (version-ids (handlers/history-type (base-request store)))))))

(deftest system-history-caps-count-over-every-type
  (let [store (history-stub-store (numbered-versions 15) (atom []))
        req   #(assoc (base-request store :params %)
                      :fhir/all-registries {"Patient" {} "Observation" {}})
        types (fn [resp] (mapv #(get-in % [:resource :resourceType]) (get-in resp [:body :entry])))]
    (testing "the first page holds the cap, across the types in turn"
      (let [resp (handlers/system-history (req {"_count" "1000"}))]
        (is (= 30 (get-in resp [:body :total])))
        (is (= 20 (count (version-ids resp))))
        (is (= "/default/fhir/_history?_count=20&_skip=20" (get (links-of resp) "next")))))
    (testing "the last page is the rest, with no next link"
      (let [resp (handlers/system-history (req {"_skip" "20"}))]
        (is (= 10 (count (version-ids resp))))
        (is (= 1 (count (distinct (types resp)))))
        (is (nil? (get (links-of resp) "next")))))))

(deftest system-history-reads-one-page-from-a-paging-store
  (let [asked (atom [])
        store (reify
                db/IFHIRStore
                (history-type [_ _ _ _]
                  (throw (ex-info "history-type must not be read when a page is answered" {})))
                db/IHistoryTypePageStore
                (history-system-page [_ _ types opts]
                  (swap! asked conj [(set types) opts])
                  {:total 500
                   :versions [{:resourceType "Observation" :id "o1" :meta {:versionId "7"}}
                              {:resourceType "Patient" :id "p1" :meta {:versionId "3"}}]}))
        resp  (handlers/system-history
               (assoc (base-request store :params {"_count" "50"})
                      :fhir/all-registries {"Patient" {} "Observation" {}}))]
    (is (= [[#{:Patient :Observation} {:since nil :skip 0 :count 20}]] @asked))
    (is (= 500 (get-in resp [:body :total])))
    (is (= ["/default/fhir/Observation/o1" "/default/fhir/Patient/p1"]
           (mapv :fullUrl (get-in resp [:body :entry]))))
    (is (= "/default/fhir/_history?_count=20&_skip=20" (get (links-of resp) "next")))))

;; ---------------------------------------------------------------------------
;; compartment-search (GET /:compartment-type/:id/:target-type)
;; ---------------------------------------------------------------------------

;; Minimal registries mirroring the R4B Patient-compartment link params:
;; Observation via subject|performer, Condition via patient (-> subject column).
(def ^:private compartment-registries
  {"Observation" {"subject"   {:type "reference" :columns [{:col "subject"}]}
                  "performer" {:type "reference" :columns [{:col "performer" :array? true}]}}
   "Condition"   {"patient"   {:type "reference" :columns [{:col "subject"}]}}})

(defn- compartment-store
  "A store seeded with Observations/Conditions for two patients."
  []
  (let [store (make-store)
        ref   (fn [pid] {:reference (str "Patient/" pid)})]
    (db/create-resource store tenant :Observation "o1" {:resourceType "Observation" :id "o1" :subject (ref "p1")})
    (db/create-resource store tenant :Observation "o2" {:resourceType "Observation" :id "o2" :subject (ref "p1")})
    (db/create-resource store tenant :Observation "o3" {:resourceType "Observation" :id "o3" :subject (ref "p2")})
    (db/create-resource store tenant :Condition   "c1" {:resourceType "Condition"   :id "c1" :subject (ref "p1")})
    store))

(defn- compartment-request
  [store compartment-id target-type & {:keys [params]}]
  {:fhir/store store
   :fhir/all-registries compartment-registries
   :query-params (or params {})
   :path-params {:tenant-id tenant
                 :compartment-type "Patient"
                 :compartment-id compartment-id
                 :target-type target-type}})

(deftest compartment-search-returns-only-members-of-the-compartment
  (let [resp (handlers/compartment-search (compartment-request (compartment-store) "p1" "Observation"))]
    (is (= 200 (:status resp)))
    (is (= "searchset" (get-in resp [:body :type])))
    (is (= 2 (get-in resp [:body :total])))
    (is (= #{"o1" "o2"} (set (map (comp :id :resource) (get-in resp [:body :entry])))))))

(deftest compartment-search-excludes-other-patients
  (let [resp (handlers/compartment-search (compartment-request (compartment-store) "p2" "Observation"))]
    (is (= 1 (get-in resp [:body :total])))
    (is (= ["o3"] (mapv (comp :id :resource) (get-in resp [:body :entry]))))))

(deftest compartment-search-wildcard-spans-all-member-types
  (let [resp (handlers/compartment-search (compartment-request (compartment-store) "p1" "*"))]
    (is (= 200 (:status resp)))
    (is (= 3 (get-in resp [:body :total]))
        "two Observations and one Condition for p1")))

(deftest compartment-search-unknown-compartment-type-is-400
  (let [resp (handlers/compartment-search
               (assoc-in (compartment-request (compartment-store) "p1" "Observation")
                         [:path-params :compartment-type] "Bogus"))]
    (is (= 400 (:status resp)))
    (is (= "OperationOutcome" (get-in resp [:body :resourceType])))))

(deftest compartment-search-non-member-target-is-400
  (let [resp (handlers/compartment-search (compartment-request (compartment-store) "p1" "Medication"))]
    (is (= 400 (:status resp)))
    (is (re-find #"not a member" (get-in resp [:body :issue 0 :diagnostics])))))

(deftest compartment-search-empty-result-is-empty-bundle
  (let [resp (handlers/compartment-search (compartment-request (compartment-store) "nobody" "Observation"))]
    (is (= 200 (:status resp)))
    (is (= 0 (get-in resp [:body :total])))
    (is (empty? (get-in resp [:body :entry])))))

(deftest compartment-search-paginates-with-next-link
  (let [resp (handlers/compartment-search
               (compartment-request (compartment-store) "p1" "Observation"
                                    :params {"_count" "1" "_skip" "0"}))]
    (is (= 1 (count (get-in resp [:body :entry]))))
    (is (some #(= "next" (:relation %)) (get-in resp [:body :link]))
        "a full page yields a next link")))

;; ---------------------------------------------------------------------------
;; _include over nested reference columns (:sub-col)
;; ---------------------------------------------------------------------------

(def ^:private appointment-registries
  "Appointment's `actor` is the R4B search parameter whose FHIRPath is
   `Appointment.participant.actor`, so the registry resolves it to a nested
   column. `service-provider` is the flat shape, kept here so the two paths are
   covered by the same fixture."
  {"Appointment"  {"actor"            {:type "reference"
                                       :target ["Practitioner" "Location"]
                                       :columns [{:col "participant"
                                                  :fhir-type "BackboneElement"
                                                  :array? true
                                                  :sub-col "actor"
                                                  :sub-fhir-type "Reference"
                                                  :sub-array? false}]}
                   "service-provider" {:type "reference"
                                       :target ["Organization"]
                                       :columns [{:col "serviceProvider"
                                                  :fhir-type "Reference"
                                                  :array? false}]}}
   "Practitioner" {}
   "Location"     {}
   "Organization" {}})

(defn- appointment-store
  "One Appointment with two participants and an organization, plus the three
   resources they reference."
  []
  (let [store (make-store)]
    (db/create-resource store tenant :Practitioner "pr1"
                        {:resourceType "Practitioner" :id "pr1"
                         :name [{:family "Reyes"}]})
    (db/create-resource store tenant :Location "loc1"
                        {:resourceType "Location" :id "loc1" :name "Clinic B"})
    (db/create-resource store tenant :Organization "org1"
                        {:resourceType "Organization" :id "org1" :name "Breeze"})
    (db/create-resource store tenant :Appointment "a1"
                        {:resourceType "Appointment" :id "a1"
                         :participant [{:actor {:reference "Practitioner/pr1"}}
                                       {:actor {:reference "Location/loc1"}}]
                         :serviceProvider {:reference "Organization/org1"}})
    store))

(defn- appointment-search-request
  [store params]
  {:fhir/store           store
   :fhir/resource-type   "Appointment"
   :fhir/search-registry (get appointment-registries "Appointment")
   :fhir/all-registries  appointment-registries
   :path-params          {:tenant-id tenant}
   :query-params         params
   :headers              {}})

(defn- included-ids [resp]
  (->> (get-in resp [:body :entry])
       (filter #(= "include" (get-in % [:search :mode])))
       (map (comp :id :resource))
       set))

(deftest include-resolves-a-nested-reference-column
  (let [resp (handlers/search-type
               (appointment-search-request (appointment-store)
                                           {"_include" "Appointment:actor"}))]
    (is (= 200 (:status resp)))
    (is (= #{"pr1" "loc1"} (included-ids resp))
        "Appointment.participant.actor is a :sub-col; reading the participant
         elements alone finds no :reference and yields no include entries")))

(deftest include-resolves-every-entry-of-a-repeating-column
  (let [resp (handlers/search-type
               (appointment-search-request (appointment-store)
                                           {"_include" "Appointment:actor"}))]
    (is (= 2 (count (included-ids resp)))
        "one include entry per participant, not just the first")))

(deftest include-still-resolves-a-top-level-reference-column
  (let [resp (handlers/search-type
               (appointment-search-request (appointment-store)
                                           {"_include" "Appointment:service-provider"}))]
    (is (= #{"org1"} (included-ids resp)))))

(deftest include-entries-do-not-displace-the-matches
  (let [resp (handlers/search-type
               (appointment-search-request (appointment-store)
                                           {"_include" "Appointment:actor"}))
        matches (->> (get-in resp [:body :entry])
                     (filter #(= "match" (get-in % [:search :mode])))
                     (map (comp :id :resource)))]
    (is (= ["a1"] (vec matches)))))

(deftest column-references-reads-a-nested-reference
  (let [column-references #'handlers/column-references
        appt {:participant [{:actor {:reference "Practitioner/pr1"}}
                            {:actor {:reference "Location/loc1"}}]}]
    (is (= ["Practitioner/pr1" "Location/loc1"]
           (vec (column-references appt {:col "participant" :sub-col "actor"}))))))

(deftest column-references-tolerates-a-single-element-and-an-absent-one
  (let [column-references #'handlers/column-references]
    (is (= ["Practitioner/pr1"]
           (vec (column-references {:participant {:actor {:reference "Practitioner/pr1"}}}
                                   {:col "participant" :sub-col "actor"})))
        "a repeating element stored as a bare map")
    (is (empty? (column-references {} {:col "participant" :sub-col "actor"})))
    (is (empty? (column-references {:participant [{}]} {:col "participant" :sub-col "actor"}))
        "a participant carrying no actor")))

;; ---------------------------------------------------------------------------
;; _include over a Reference-valued extension (:extension-url)
;; ---------------------------------------------------------------------------

(def ^:private attending-url
  "https://example.org/StructureDefinition/encounter-attending-provider")

(def ^:private other-url
  "https://example.org/StructureDefinition/some-other-reference")

(def ^:private extension-column
  "The column `server.search-registry` emits for a reference SearchParameter
   over `Encounter.extension.where(url='<url>').value` that no profile
   promotes."
  {:col "extension" :fhir-type "Extension" :array? true :extension-url attending-url})

(def ^:private encounter-registries
  {"Encounter"        {"patient"            {:type "reference"
                                             :target ["Patient"]
                                             :columns [{:col "subject"
                                                        :fhir-type "Reference"
                                                        :array? false}]}
                       "participant"        {:type "reference"
                                             :target ["Practitioner" "PractitionerRole"]
                                             :columns [{:col "participant"
                                                        :fhir-type "BackboneElement"
                                                        :array? true
                                                        :sub-col "individual"
                                                        :sub-fhir-type "Reference"
                                                        :sub-array? false}]}
                       "attending-provider" {:type "reference"
                                             :target ["Practitioner"]
                                             :columns [extension-column]}}
   "Patient"          {}
   "Practitioner"     {}
   "PractitionerRole" {}
   "Organization"     {}})

(defn- encounter-store
  "A visit whose attending participant is a PractitionerRole and whose
   attending-provider extension names the role's Practitioner, beside another
   Reference-valued extension the parameter must not follow, and a second
   patient's visit naming another Practitioner."
  []
  (let [store (make-store)]
    (db/create-resource store tenant :Patient "p1" {:resourceType "Patient" :id "p1"})
    (db/create-resource store tenant :Patient "p2" {:resourceType "Patient" :id "p2"})
    (db/create-resource store tenant :Practitioner "pr1"
                        {:resourceType "Practitioner" :id "pr1"
                         :name [{:family "Reyes" :text "Ana Reyes"}]})
    (db/create-resource store tenant :Practitioner "pr2"
                        {:resourceType "Practitioner" :id "pr2"
                         :name [{:family "Other"}]})
    (db/create-resource store tenant :PractitionerRole "role1"
                        {:resourceType "PractitionerRole" :id "role1"
                         :practitioner {:reference "Practitioner/pr1"}})
    (db/create-resource store tenant :Organization "org1"
                        {:resourceType "Organization" :id "org1" :name "Breeze"})
    (db/create-resource store tenant :Encounter "e1"
                        {:resourceType "Encounter" :id "e1"
                         :subject {:reference "Patient/p1"}
                         :participant [{:individual {:reference "PractitionerRole/role1"}}]
                         :extension [{:url other-url
                                      :valueReference {:reference "Organization/org1"}}
                                     {:url attending-url
                                      :valueReference {:reference "Practitioner/pr1"}}]})
    (db/create-resource store tenant :Encounter "e2"
                        {:resourceType "Encounter" :id "e2"
                         :subject {:reference "Patient/p2"}
                         :extension [{:url attending-url
                                      :valueReference {:reference "Practitioner/pr2"}}]})
    store))

(defn- encounter-search-request
  [store params]
  {:fhir/store           store
   :fhir/resource-type   "Encounter"
   :fhir/search-registry (get encounter-registries "Encounter")
   :fhir/all-registries  encounter-registries
   :path-params          {:tenant-id tenant}
   :query-params         params
   :headers              {}})

(deftest column-references-reads-only-the-named-extension
  (let [column-references #'handlers/column-references
        enc {:extension [{:url other-url :valueReference {:reference "Organization/org1"}}
                         {:url attending-url :valueReference {:reference "Practitioner/pr1"}}
                         {:url attending-url :valueString "not a reference"}]}]
    (is (= ["Practitioner/pr1"] (vec (column-references enc extension-column)))
        "the extension's valueReference, and no other extension's")
    (is (empty? (column-references {} extension-column)))
    (is (empty? (column-references {:extension [{:url other-url
                                                 :valueReference {:reference "Organization/org1"}}]}
                                   extension-column)))))

(deftest include-resolves-a-reference-extension-column
  (let [resp (handlers/search-type
               (encounter-search-request (encounter-store)
                                         {"_id" "e1"
                                          "_include" "Encounter:attending-provider"}))]
    (is (= 200 (:status resp)))
    (is (= #{"pr1"} (included-ids resp))
        "the attending-provider extension's Practitioner, not the Organization
         another extension names")))

(deftest include-of-an-extension-passes-the-patient-compartment
  ;; A patient token searches through the compartment-filtering store. The
  ;; Encounter is confined to the launch patient; the included Practitioner
  ;; and PractitionerRole lie outside the Patient compartment and pass, as
  ;; they do for `Encounter:participant`.
  (let [store (compartment/filtering-store (encounter-store)
                                           {:patient-id "p1"
                                            :all-registries encounter-registries})
        resp (handlers/search-type
               (encounter-search-request store
                                         {"_include" ["Encounter:participant"
                                                      "Encounter:attending-provider"]}))
        matches (->> (get-in resp [:body :entry])
                     (filter #(= "match" (get-in % [:search :mode])))
                     (map (comp :id :resource)))]
    (is (= 200 (:status resp)))
    (is (= ["e1"] (vec matches)) "only the launch patient's visit")
    (is (= #{"role1" "pr1"} (included-ids resp))
        "the role from the participant and its Practitioner from the extension")))

;; ---------------------------------------------------------------------------
;; Bundle.total on a paginated searchset
;; ---------------------------------------------------------------------------

(defn- patients! [store n]
  (dotimes [i n]
    (db/create-resource store tenant :Patient (str "p" i)
                        {:resourceType "Patient" :id (str "p" i)
                         :name [{:family (str "F" i)}]})))

(defn- search-patients [store params]
  (handlers/search-type (base-request store :params params)))

(deftest search-total-is-the-match-count-not-the-page-size
  (let [store (make-store)]
    (patients! store 7)
    (let [resp (search-patients store {"_count" "3"})]
      (is (= 3 (count (get-in resp [:body :entry]))))
      (is (= 7 (get-in resp [:body :total]))
          "the defect this replaces reported 3, the _count"))))

(deftest search-total-on-a-short-page-needs-no-count
  (let [store (make-store)]
    (patients! store 4)
    (is (= 4 (get-in (search-patients store {"_count" "50"}) [:body :total])))))

(deftest search-total-on-a-short-page-accounts-for-the-skip
  (let [store (make-store)]
    (patients! store 5)
    (is (= 5 (get-in (search-patients store {"_count" "3" "_skip" "3"}) [:body :total]))
        "the last page holds 2, and 3 were skipped")))

(deftest search-total-none-omits-the-element
  (let [store (make-store)]
    (patients! store 7)
    (let [resp (search-patients store {"_count" "3" "_total" "none"})]
      (is (= 200 (:status resp)))
      (is (not (contains? (:body resp) :total))
          "Bundle.total is 0..1: omitted says nothing, a wrong number lies")
      (is (some #(= "next" (:relation %)) (get-in resp [:body :link]))
          "without a total the older full-page rule still drives the next link"))))

(deftest search-next-link-is-withheld-on-an-exact-final-page
  (let [store (make-store)]
    (patients! store 4)
    (let [resp (search-patients store {"_count" "2" "_skip" "2"})]
      (is (= 4 (get-in resp [:body :total])))
      (is (= 2 (count (get-in resp [:body :entry]))))
      (is (nil? (some #(= "next" (:relation %)) (get-in resp [:body :link])))
          "a full page that exhausts the total has nothing after it"))))

(deftest search-next-link-survives-when-more-pages-remain
  (let [store (make-store)]
    (patients! store 5)
    (let [resp (search-patients store {"_count" "2" "_skip" "2"})]
      (is (= 5 (get-in resp [:body :total])))
      (is (some #(= "next" (:relation %)) (get-in resp [:body :link]))))))


;; ---------------------------------------------------------------------------
;; If-Match preconditions on PUT / PATCH / DELETE
;;
;; The store-level :if-match tests hand the option straight to the protocol,
;; so nothing there exercises the header. These do. The assertion that
;; matters throughout is the version left in the store, not the status code:
;; an If-Match the server drops on the floor answers a cheerful 200 while
;; overwriting whatever a concurrent writer put there.
;; ---------------------------------------------------------------------------

(defn- run
  "Invoke a handler through the same exception middleware the router wraps it
   in, so a store's 412 ex-info arrives as a response rather than escaping."
  [handler req]
  ((middleware/wrap-fhir-exceptions handler) req))

(defn- stored-version
  "The versionId currently in the store, or nil if nothing is there."
  [store id]
  (get-in (db/read-resource store tenant (keyword resource-type) id)
          [:meta :versionId]))

(defn- seed-patient!
  "A Patient in the store, returned as [id current-version]."
  [store]
  (let [id (get-in (create-patient! store
                                    :body {:resourceType "Patient"
                                           :gender "male"
                                           :name [{:family "Test"}]})
                   [:body :id])]
    [id (stored-version store id)]))

(defn- if-match-headers [if-match]
  (if (some? if-match) {"if-match" if-match} {}))

(defn- put!
  [store id if-match]
  (run handlers/update-resource
       (base-request store :id id
                     :headers (if-match-headers if-match)
                     :body {:resourceType "Patient" :id id :gender "female"})))

(defn- patch!
  [store id if-match]
  (run handlers/patch-resource
       (base-request store :id id
                     :headers (if-match-headers if-match)
                     :body [{:op "replace" :path "/gender" :value "female"}])))

(defn- delete!
  [store id if-match]
  (run handlers/delete-resource
       (base-request store :id id :headers (if-match-headers if-match))))

(def ^:private write-verbs
  "The three verbs that accept a version guard, each as [label fn]."
  [["PUT" put!] ["PATCH" patch!] ["DELETE" delete!]])

(defn- deleted-or-advanced?
  "A write that went through: the resource is gone (DELETE) or carries a
   version other than the one guarded on."
  [store id before]
  (let [after (stored-version store id)]
    (or (nil? after) (not= before after))))

;; --- forms of a matching guard: all three must be honoured, not dropped ---

(deftest if-match-accepts-the-weak-etag-form
  (doseq [[verb write!] write-verbs]
    (testing verb
      (let [store (make-store)
            [id v1] (seed-patient! store)
            resp (write! store id (str "W/\"" v1 "\""))]
        (is (contains? #{200 204} (:status resp)))
        (is (deleted-or-advanced? store id v1))))))

(deftest if-match-accepts-the-strong-etag-form
  (doseq [[verb write!] write-verbs]
    (testing verb
      (let [store (make-store)
            [id v1] (seed-patient! store)
            resp (write! store id (str "\"" v1 "\""))]
        (is (contains? #{200 204} (:status resp)))
        (is (deleted-or-advanced? store id v1))))))

(deftest if-match-accepts-a-bare-version-id
  (doseq [[verb write!] write-verbs]
    (testing verb
      (let [store (make-store)
            [id v1] (seed-patient! store)
            resp (write! store id v1)]
        (is (contains? #{200 204} (:status resp)))
        (is (deleted-or-advanced? store id v1))))))

;; --- If-Match: * (RFC 7232 §3.1) ---

(deftest if-match-star-matches-any-existing-representation
  (doseq [[verb write!] write-verbs]
    (testing verb
      (let [store (make-store)
            [id v1] (seed-patient! store)
            resp (write! store id "*")]
        (is (contains? #{200 204} (:status resp)))
        (is (deleted-or-advanced? store id v1))))))

(deftest if-match-star-against-a-missing-resource-is-412
  (doseq [[verb write!] write-verbs]
    (testing verb
      (let [store (make-store)
            resp (write! store "no-such-patient" "*")]
        (is (= 412 (:status resp)))
        (is (nil? (stored-version store "no-such-patient"))
            "* must not create the resource it was guarding against")))))

(deftest if-match-star-does-not-revive-a-deleted-resource
  (let [store (make-store)
        [id _] (seed-patient! store)]
    (delete! store id nil)
    (let [resp (put! store id "*")]
      (is (= 412 (:status resp)))
      (is (nil? (stored-version store id))
          "a deleted resource has no current representation for * to match"))))

;; --- a guard the server cannot act on must fail, never be ignored ---

(deftest malformed-if-match-is-rejected-and-writes-nothing
  (doseq [[verb write!] write-verbs
          bad ["not-an-etag!" "W/\"1" "\"1" "W/\"\"" "  " "W/\"a b\""]]
    (testing (str verb " " (pr-str bad))
      (let [store (make-store)
            [id v1] (seed-patient! store)
            resp (write! store id bad)]
        (is (= 400 (:status resp))
            "a malformed guard is a request-syntax fault, not a stale version")
        (is (= "OperationOutcome" (get-in resp [:body :resourceType])))
        (is (= v1 (stored-version store id))
            "the write must not have happened")))))

(deftest a-list-of-etags-is-rejected-rather-than-silently-narrowed
  (doseq [[verb write!] write-verbs]
    (testing verb
      (let [store (make-store)
            [id v1] (seed-patient! store)
            resp (write! store id (str "W/\"" v1 "\", W/\"99\""))]
        (is (= 400 (:status resp)))
        (is (= v1 (stored-version store id))
            "taking the first ETag would drop the rest of the precondition")))))

(deftest stale-but-well-formed-if-match-is-412
  (doseq [[verb write!] write-verbs
          spelling [(fn [_] "99") (fn [_] "W/\"99\"") (fn [_] "\"99\"")]]
    (testing verb
      (let [store (make-store)
            [id v1] (seed-patient! store)
            resp (write! store id (spelling v1))]
        (is (= 412 (:status resp)))
        (is (= v1 (stored-version store id)))))))

(deftest if-match-against-a-missing-resource-is-412
  (doseq [[verb write!] write-verbs]
    (testing verb
      (let [store (make-store)
            resp (write! store "no-such-patient" "W/\"1\"")]
        (is (= 412 (:status resp)))
        (is (nil? (stored-version store "no-such-patient"))
            "PUT upserts only when the client asked for no precondition")))))

;; --- the regression itself ---

(deftest a-supplied-if-match-never-degrades-to-an-unconditional-write
  (testing "every spelling of a guard on a version that is not current is refused"
    (doseq [[verb write!] write-verbs
            ;; Each of these once parsed to nil, which read as "no
            ;; precondition supplied" and let the write through unguarded.
            guard ["\"99\"" "99" "*junk*" "W/99" "etag-99"]]
      (testing (str verb " " (pr-str guard))
        (let [store (make-store)
              [id v1] (seed-patient! store)
              resp (write! store id guard)]
          (is (not (contains? #{200 204} (:status resp)))
              "a guard the client set must never come back as success")
          (is (= v1 (stored-version store id))
              "and must never let the write land"))))))

(deftest no-if-match-header-still-writes-unconditionally
  (testing "PUT upserts a resource that is not there"
    (let [store (make-store)
          resp (put! store "client-chosen-id" nil)]
      (is (= 201 (:status resp)))
      (is (some? (stored-version store "client-chosen-id")))))
  (doseq [[verb write!] write-verbs]
    (testing verb
      (let [store (make-store)
            [id v1] (seed-patient! store)
            resp (write! store id nil)]
        (is (contains? #{200 204} (:status resp)))
        (is (deleted-or-advanced? store id v1))))))

;; ---------------------------------------------------------------------------
;; Preconditions inside a transaction Bundle
;;
;; Everything above routes through parse-if-match, so an instance-level
;; guard either holds or the write is refused. A Bundle entry carries its
;; guard in `entry.request.ifMatch` and has to answer for it the same way.
;;
;; The failure mode this section pins is narrower than a wrong status code:
;; the transaction handler wraps whatever the store hands back in a 200, so
;; a store that RETURNS a conflict OperationOutcome instead of throwing gets
;; that refusal delivered under a success status line. A client that reads
;; the status — the ordinary thing to do — records a write that was refused.
;; ---------------------------------------------------------------------------

(defn- transaction!
  "POST a Bundle to the system-level transaction endpoint."
  [store bundle]
  (run (handlers/transaction {})
       {:fhir/store store
        :path-params {:tenant-id tenant}
        :body-params bundle}))

(defn- put-bundle
  "A one-entry transaction Bundle that PUTs `id`, optionally guarded."
  [id if-match]
  {:resourceType "Bundle"
   :type "transaction"
   :entry [{:resource {:resourceType "Patient" :id id :gender "female"}
            :request (cond-> {:method "PUT" :url (str resource-type "/" id)}
                       if-match (assoc :ifMatch if-match))}]})

(def ^:private cas-conflict-outcome
  "The value fhir-store-datomic's transact-transaction returns when a
   Bundle entry's compare-and-set fails."
  {:resourceType "OperationOutcome"
   :issue [{:severity "error"
            :code "conflict"
            :diagnostics "Transaction conflict: :db.error/cas-failed"}]})

(defn- outcome-returning-store
  "A store whose transact-transaction RETURNS `outcome` rather than
   throwing — the shape fhir-store-datomic produces on a failed
   precondition. Reproduces it here without putting Datomic on this
   module's classpath."
  [outcome]
  (reify db/IFHIRStore
    (transact-transaction [_ _ _] outcome)))

(deftest a-conflict-outcome-from-the-store-is-not-answered-as-success
  (let [resp (transaction! (outcome-returning-store cas-conflict-outcome)
                           (put-bundle "p1" "W/\"1\""))]
    (is (not= 200 (:status resp))
        "a conflict OperationOutcome under a 200 status line is a refused
         write that every 2xx-means-success client records as saved")
    (is (= 412 (:status resp))
        "a failed precondition is the same 412 the instance-level paths give")
    (is (= "OperationOutcome" (get-in resp [:body :resourceType])))))

(deftest a-non-conflict-failure-outcome-is-not-answered-as-success
  (testing "the `exception` code takes the same path as `conflict`"
    (let [outcome {:resourceType "OperationOutcome"
                   :issue [{:severity "error"
                            :code "exception"
                            :diagnostics "Transaction failed: boom"}]}
          resp (transaction! (outcome-returning-store outcome)
                             (put-bundle "p1" nil))]
      (is (not= 200 (:status resp)))
      (is (<= 400 (:status resp) 599)))))

(deftest a-bundle-entry-guard-is-honoured-end-to-end
  (testing "a stale guard on a Bundle entry refuses the write"
    (let [store (make-store)
          [id v1] (seed-patient! store)
          resp (transaction! store (put-bundle id "W/\"99\""))]
      (is (not= 200 (:status resp))
          "the entry asked for a precondition and it did not hold")
      (is (= v1 (stored-version store id))
          "a Bundle entry's ifMatch must not decay into an unconditional
           write any more than the header form may")))
  (testing "a matching guard still lets the write through"
    (let [store (make-store)
          [id v1] (seed-patient! store)
          resp (transaction! store (put-bundle id (str "W/\"" v1 "\"")))]
      (is (= 200 (:status resp)))
      (is (not= v1 (stored-version store id))))))

;; ---------------------------------------------------------------------------
;; PATCH inside a Bundle
;;
;; No store has a PATCH arm in its Bundle path, so a PATCH entry used to
;; contribute no tx data and then be reported as a 200 carrying the
;; unchanged resource. It is resolved here into a guarded PUT instead. The
;; assertion that matters is the resource in the store, not the status:
;; "200 OK" over an untouched resource is the shape being ruled out.
;; ---------------------------------------------------------------------------

(def ^:private patch-ops
  [{:op "replace" :path "/gender" :value "female"}])

(defn- base64 [^String s]
  (.encodeToString (java.util.Base64/getEncoder)
                   (.getBytes s java.nio.charset.StandardCharsets/UTF_8)))

(defn- patch-binary
  "The shape FHIR puts a patch document in a Bundle entry, and the one jib3's
   session transport sends: a Binary carrying the base64 patch body."
  [ops]
  {:resourceType "Binary"
   :contentType "application/json-patch+json"
   :data (base64 (json/write-value-as-string ops))})

(defn- patch-bundle [bundle-type id resource if-match]
  {:resourceType "Bundle"
   :type bundle-type
   :entry [{:resource resource
            :request (cond-> {:method "PATCH" :url (str resource-type "/" id)}
                       if-match (assoc :ifMatch if-match))}]})

(defn- stored-gender [store id]
  (:gender (db/read-resource store tenant (keyword resource-type) id)))

(deftest a-patch-entry-carried-as-a-binary-is-applied
  (doseq [bundle-type ["transaction" "batch"]]
    (testing bundle-type
      (let [store (make-store)
            [id v1] (seed-patient! store)
            resp (transaction! store (patch-bundle bundle-type id
                                                   (patch-binary patch-ops) nil))]
        (is (= 200 (:status resp)))
        (is (= "female" (stored-gender store id))
            "the patch has to reach the store, not be reported as applied")
        (is (not= v1 (stored-version store id)))))))

(deftest a-patch-entry-carried-as-a-bare-operations-array-is-applied
  (let [store (make-store)
        [id _] (seed-patient! store)
        resp (transaction! store (patch-bundle "transaction" id patch-ops nil))]
    (is (= 200 (:status resp)))
    (is (= "female" (stored-gender store id)))))

(deftest a-patch-entry-is-anchored-to-the-version-it-read
  (testing "the rewritten PUT carries a guard, so a concurrent writer loses
            the race instead of being clobbered"
    (let [store (make-store)
          [id _] (seed-patient! store)
          entry (first (:entry (patch-bundle "transaction" id
                                             (patch-binary patch-ops) nil)))
          resolved (#'handlers/resolve-patch-entry store tenant entry)]
      (is (= "PUT" (get-in resolved [:request :method])))
      (is (= "W/\"1\"" (get-in resolved [:request :ifMatch]))
          "anchored to the version just read")
      (is (= "female" (:gender (:resource resolved)))))))

(deftest a-decimal-in-a-binary-patch-document-keeps-its-scale
  (let [store (make-store)
        [id _] (seed-patient! store)
        ops-json (str "[{\"op\":\"add\",\"path\":\"/extension\",\"value\":"
                      "[{\"url\":\"http://example.org/weight\",\"valueDecimal\":80.50}]}]")
        entry {:resource {:resourceType "Binary"
                          :contentType "application/json-patch+json"
                          :data (base64 ops-json)}
               :request {:method "PATCH" :url (str resource-type "/" id)}}
        resolved (#'handlers/resolve-patch-entry store tenant entry)
        value (get-in resolved [:resource :extension 0 :valueDecimal])]
    (is (instance? BigDecimal value) (pr-str value))
    (is (= 80.50M value))
    (is (= 2 (.scale ^BigDecimal value)))))

(deftest a-client-supplied-guard-on-a-patch-entry-is-not-replaced
  (testing "a stale guard the client sent is refused, not swapped for the
            version the server just read"
    (let [store (make-store)
          [id v1] (seed-patient! store)
          resp (transaction! store (patch-bundle "transaction" id
                                                 (patch-binary patch-ops)
                                                 "W/\"99\""))]
      (is (= 412 (:status resp)))
      (is (= "male" (stored-gender store id)))
      (is (= v1 (stored-version store id))))))

(deftest a-patch-entry-against-a-missing-resource-is-refused
  (testing "transaction: the whole Bundle fails"
    (let [store (make-store)
          resp (transaction! store (patch-bundle "transaction" "no-such-patient"
                                                 (patch-binary patch-ops) nil))]
      (is (= 404 (:status resp)))))
  (testing "batch: the entry fails on its own"
    (let [store (make-store)
          resp (transaction! store (patch-bundle "batch" "no-such-patient"
                                                 (patch-binary patch-ops) nil))]
      (is (= 200 (:status resp)))
      (is (clojure.string/starts-with?
           (get-in resp [:body :entry 0 :response :status]) "404")))))

(deftest an-unreadable-patch-document-is-refused-rather-than-ignored
  (doseq [[label resource] [["no document" nil]
                            ["a resource, not a patch"
                             {:resourceType "Patient" :gender "female"}]
                            ["a Binary of the wrong media type"
                             {:resourceType "Binary"
                              :contentType "text/plain"
                              :data (base64 "nope")}]]]
    (testing label
      (let [store (make-store)
            [id _] (seed-patient! store)
            resp (transaction! store (patch-bundle "transaction" id resource nil))]
        (is (= 400 (:status resp)))
        (is (= "male" (stored-gender store id))
            "an unexecuted patch must never report success")))))

(deftest a-failed-patch-entry-does-not-fail-its-batch-siblings
  (let [store (make-store)
        [good _] (seed-patient! store)
        resp (transaction! store
                           {:resourceType "Bundle"
                            :type "batch"
                            :entry [{:resource (patch-binary patch-ops)
                                     :request {:method "PATCH"
                                               :url (str resource-type "/no-such-patient")}}
                                    {:resource (patch-binary patch-ops)
                                     :request {:method "PATCH"
                                               :url (str resource-type "/" good)}}]})
        statuses (mapv #(get-in % [:response :status]) (get-in resp [:body :entry]))]
    (is (= 200 (:status resp)))
    (is (= 2 (count statuses)) "every input entry gets a response, in order")
    (is (clojure.string/starts-with? (first statuses) "404"))
    (is (clojure.string/starts-with? (second statuses) "200"))
    (is (= "female" (stored-gender store good))
        "the resolvable sibling still lands")))

;; ---------------------------------------------------------------------------
;; If-None-Match on reads
;;
;; Unlike If-Match this is allowed to fail open: a validator the server
;; cannot read costs a 304 it could have served, and answering the full 200
;; is always correct. So the reasoning here is the opposite one — breadth of
;; what is understood, and never an error.
;; ---------------------------------------------------------------------------

(defn- read-with-if-none-match [store id header]
  (handlers/read-resource
    (base-request store :id id :headers (if (some? header)
                                          {"if-none-match" header}
                                          {}))))

(deftest if-none-match-recognises-every-etag-spelling
  (let [store (make-store)
        [id v1] (seed-patient! store)]
    (doseq [header [(str "W/\"" v1 "\"") (str "\"" v1 "\"") v1 "*"
                    (str "W/\"99\", W/\"" v1 "\"")]]
      (testing (pr-str header)
        (is (= 304 (:status (read-with-if-none-match store id header))))))))

(deftest if-none-match-that-does-not-match-serves-the-resource
  (let [store (make-store)
        [id _] (seed-patient! store)]
    (doseq [header ["W/\"99\"" "\"99\"" "99" "W/\"98\", W/\"99\""]]
      (testing (pr-str header)
        (is (= 200 (:status (read-with-if-none-match store id header))))))))

(deftest an-unreadable-if-none-match-serves-the-resource-rather-than-erroring
  (let [store (make-store)
        [id _] (seed-patient! store)]
    (doseq [header ["garbage!" "W/\"1" "" "  "]]
      (testing (pr-str header)
        (is (= 200 (:status (read-with-if-none-match store id header)))
            "a cache validator is not worth failing a GET over")))))
