(ns com.breezeehr.fhir-defintions-to-malli
  (:require [charred.api :as charred]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [malli.core :as m]
            [com.breezeehr.fhir-primitives :refer [external-registry staging-fhir-registry]]
            [fipp.edn :refer [pprint] :rename {pprint fipp}]
            [net.cgrand.xforms :as xforms]
            [malli.util :as mu]
            [malli.registry :as mr]
            [com.breezeehr.fhir-shape :as shape])
  (:import (java.net URL)
           (java.nio.file Files OpenOption Paths)
           (java.nio.file.attribute FileAttribute)))

(set! *print-namespace-maps* false)

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- dedup-thread
  "Remove consecutive duplicate steps in a -> thread form.
   (-> x m/deref m/deref (mu/assoc ...)) → (-> x m/deref (mu/assoc ...))"
  [form]
  (if (and (seq? form) (= '-> (first form)))
    (let [steps (rest form)
          deduped (reduce (fn [acc step]
                            (if (= step (peek acc))
                              acc
                              (conj acc step)))
                          [] steps)]
      (apply list '-> deduped))
    form))

(defn- dedup-forms
  "Walk a form tree and dedup -> threads."
  [form]
  (cond
    (and (seq? form) (= '-> (first form)))
    (dedup-thread (apply list (first form) (map dedup-forms (rest form))))

    (seq? form)
    (apply list (map dedup-forms form))

    (vector? form)
    (mapv dedup-forms form)

    :else form))

(defn make-into-schema-form [form]
  `(~'reify ~'m/IntoSchema
            (~'-into-schema [~'_ ~'_ ~'_ ~'options] ~(dedup-forms form))))

(def java-reserved-words
  #{"abstract" "continue" "for" "new" "switch"
    "assert" "default" "goto" "package" "synchronized"
    "boolean" "do" "if" "private" "this"
    "break" "double" "implements" "protected" "throw"
    "byte" "else" "import" "public" "throws"
    "case" "enum" "instanceof" "return" "transient"
    "catch" "extends" "int" "short" "try"
    "char" "final" "interface" "static" "void"
    "class" "finally" "long" "strictfp" "volatile"
    "const" "float" "native" "super" "while"})

(defn munge-ns [s]
  (when s
    (let [parts (str/split s #"\.")]
      (str/join "."
                (map (fn [p]
                       (let [p' (str/replace p "_" "-")]
                         (if (xforms/some (filter #(.startsWith p' %)) java-reserved-words)
                           (str "-" p')
                           p')))
                     parts)))))

(def ^:private base-ns-prefix
  "Base namespace prefix for FHIR StructureDefinitions (without version)."
  "org.hl7.fhir.StructureDefinition")

(defn kw->type-name
  "Extract the type name from a schema keyword.
   :org.hl7.fhir.StructureDefinition.Bundle/v4-3-0 => \"Bundle\""
  [k]
  (last (str/split (namespace k) #"\.")))

(defn discover-versions
  "Given a schema keyword (or its namespace prefix + type name), use the classloader
   to discover which versions are available on the classpath.
   Returns a seq of version strings like (\"v4-3-0\" \"v8-0-1\")."
  [ns-prefix type-name]
  (let [dir-path (str (str/replace (str ns-prefix "." type-name) "." "/") "/")
        cl (.getContextClassLoader (Thread/currentThread))
        url (.getResource cl dir-path)]
    (when url
      (let [dir (io/file url)]
        (when (.isDirectory dir)
          (into []
                (comp (filter #(.endsWith (.getName ^java.io.File %) ".cljc"))
                      (map #(str/replace (.getName ^java.io.File %) ".cljc" ""))
                      (map #(str/replace % "_" "-")))
                (.listFiles dir)))))))

(defn strip-canonical-version
  "Drop a `|version` suffix from a canonical URL. The pipe is illegal in a URL
   path; FHIR uses it to pin a canonical to a specific published version."
  ^String [^String u]
  (let [idx (.indexOf u "|")]
    (if (pos? idx) (.substring u 0 idx) u)))

(defn canonical-version
  "The `|version` suffix of a canonical URL, or nil when it carries no pin."
  [^String u]
  (let [idx (.indexOf u "|")]
    (when (pos? idx) (.substring u (inc idx)))))

(defn uri->kw2
  "The schema keyword of the definition at canonical `x` published at `version`.

   This is a definition's identity -- call it with a StructureDefinition's own
   :url and :version. A *reference* names a canonical and leaves the version to
   resolution against the referencing package (`resolve-canonical-kw`); stamping
   the referrer's version onto it names a schema that need not exist."
  [^String x version]
  (let [;; Strip |version suffix (e.g. "...artifact-versionAlgorithm|5.3.0-ballot-tc1")
        ;; The pipe is illegal in a URL path and the version is passed separately.
        x     (let [idx (.indexOf x "|")]
                (if (pos? idx) (.substring x 0 idx) x))
        url   ^URL (io/as-url x)
        base  (reverse (str/split (.getHost url) #"\."))
        path  (into [] (remove empty?) (str/split (.getPath url) #"\/"))
        ppath (into [] (butlast path))
        l     (last path)
        ;; Replace dots in the name with hyphens so they don't become
        ;; Clojure namespace segments (e.g. xver extensions like
        ;; extension-Questionnaire.item.answerConstraint)
        type-name (munge-ns (str/replace l "." "-"))
        ver  (str "v" (str/replace version "." "-"))]
    ;; Layout: :org.hl7...StructureDefinition.<type-name>/<version>
    ;; This puts the type name as a directory so versions can be discovered
    ;; via classloader getResource on the parent path.
    (keyword (munge-ns (str/join "." (-> []
                                         (into base)
                                         (into ppath)
                                         (conj type-name))))
             ver)))

(defn- lookup-kw
  "Look up a keyword in a registry map by type name (last segment of namespace).
   When `base-prefix` and `version` are provided, falls back to constructing a keyword."
  ([registry-map m-code]
   (first (filter #(= (kw->type-name %) m-code) (keys registry-map))))
  ([registry-map m-code base-prefix version]
   (or (first (filter #(= (kw->type-name %) m-code) (keys registry-map)))
       (keyword (str base-prefix "." m-code)
                (str "v" (str/replace version "." "-"))))))

(defn underscore-attr [k]
  (keyword (namespace k) (str "_" (name k))))

(defn kw->ns-sym
  "Converts a keyword like :org.hl7.fhir.../Foo to the symbol org.hl7.fhir...Foo."
  [k]
  (symbol (str (namespace k) "." (name k))))

(defn kw->sch-sym
  "Converts a keyword to a symbol referencing its `sch` var."
  [k]
  (symbol (str (namespace k) "." (name k)) "sch"))

(defn kw->full-sch-sym
  "Converts a keyword to a symbol referencing its `full-sch` var."
  [k]
  (symbol (str (namespace k) "." (name k)) "full-sch"))

(defn kw->lazy-sch-form
  "Generate a form that lazily resolves a schema keyword's sch var at runtime.
   Produces: @(requiring-resolve 'some.ns/sch)"
  [k]
  `(~'deref (~'requiring-resolve '~(kw->sch-sym k))))

;; ---------------------------------------------------------------------------
;; Dynamic state
;; ---------------------------------------------------------------------------

(def ^:dynamic *schema-atom* nil)
(def ^:dynamic *references-atom* nil)
(def ^:dynamic *local-registry* nil)
(def ^:dynamic *recursive-references* nil)
(def ^:dynamic *base-refs* nil)

(def ^:dynamic *element-order*
  "Snapshot-derived XML child order for the StructureDefinition being compiled,
   as {dotted-path -> [child-key ...]}. FHIR XML requires children in
   StructureDefinition order; malli entry order does not preserve it."
  nil)

(def ^:dynamic *element-min*
  "Snapshot-derived minimum cardinality for the StructureDefinition being
   compiled, as {[id-segment ...] -> min}.

   The walk consumes the DIFFERENTIAL, and a differential that only restates an
   element's type restates neither its `min` nor its `max`. Across the two CDA
   packages, 304 of the 865 single-`type.profile` elements carry no `min` key at
   all -- `Observation.author` and `component:allergies.section` alike -- so the
   element the walk is holding cannot tell an optional child from a mandatory
   one. The snapshot can, and does for every one of them. Reading `min` off the
   ElementDefinition in hand and treating a missing key as 0 would read the
   section and entry arms as optional and drop exactly the narrowing
   `*honor-child-type-profile*` exists to provide."
  nil)

(def ^:dynamic *element-max*
  "Snapshot-derived maximum cardinality (the FHIR string, \"*\" included) for the
   StructureDefinition being compiled, as {[id-segment ...] -> max}. The
   counterpart of `*element-min*`, read for the same reason: a slice's own
   differential element is often silent on the bound the snapshot states."
  nil)

(def ^:dynamic *canonical-index*
  "Canonical StructureDefinition URL (no `|version` pin) -> ordered vector of
   {:pkg-id :pkg-version :version :kw}, built by `gen/canonical-index` from a
   pre-scan of every plan in the run.

   Nil when no driver supplies one; resolution then falls back to the by-name
   scan of the schema atom and to keywords built from the referencing
   definition's own version (`legacy-type-code-kw`, `legacy-profile-kw`)."
  nil)

(def ^:dynamic *current-package*
  "The package whose definitions are being generated, as
   {:id :version :dependencies}, plus what `gen/prepare-packages` adds:

     :closure            the run's package ids this package can see -- itself and
                         its transitive declared dependencies;
     :dependency-run-ids declared dependency id -> the run package standing in
                         for it (hl7.fhir.r4.core -> hl7.fhir.r4b.core);
     :overrides          canonical (no pin) -> the version to use, settling a
                         reference the closure leaves ambiguous.

   FHIR resolves a canonical against the *referencing* package's declared
   dependencies, so this is what makes a reference interpretable. Nil, or a
   package with no :closure, lets a reference see every package in the run."
  nil)

(def ^:dynamic *referencing-definition*
  "{:version :fhirVersion :url} of the StructureDefinition being walked, bound by
   `structure-definition->schema`. The url only names the definition in
   `*uncompiled-slices*` reports.

   Not consulted to resolve a reference the index covers -- a reference's
   version comes from resolution, never from the referrer. Only the fallbacks
   read it: a canonical the run defines nowhere, which must then name a schema
   the driver seeded at this version (`unindexed-kw`), and the pre-index lookups
   kept for drivers that bind no index."
  nil)

(def ^:dynamic *known-canonical-kws*
  "Every schema keyword the canonical index promises will be generated in this
   run. A forward reference resolved through the index is not in the schema atom
   yet, so this is what tells the last-resort guard that the namespace is coming."
  #{})

(def ^:dynamic *defer-unready-base*
  "When true, a baseDefinition the canonical index says this run will generate,
   but which is not resolvable yet, raises ::base-not-ready instead of being
   patched against nil.

   A nil base is not a partial failure -- the walk has no structure to descend
   into, so the differential's elements are never visited and the definition is
   emitted with almost nothing. It does not throw, so a driver that retries
   failures never revisits it. Only enable this where reprocessing is safe:
   the later attempt must be able to replace the earlier one everywhere it was
   recorded, aliases included."
  false)

(def ^:dynamic *unresolved-profiles*
  "Optional atom collecting profile canonicals no package in the run defines, so
   the driver can report them instead of degrading them silently."
  nil)

(def ^:dynamic *honor-child-type-profile*
  "When true, a non-slice child element declaring exactly ONE type.profile refs
   that profile's schema instead of the declared base type.

   Off by default. In kind=resource packages `write-single-schema!` turns
   transitive references into hard `:require` edges, where the reference cycles
   this creates (a profile whose child refs a profile that refs back) are load
   failures rather than lazy refs. CDA is kind=logical, where `[:ref kw]`
   resolves through the requiring-resolve registry with no namespace edge, so
   only the CDA driver binds this true.

   Multi-profile types are never narrowed -- type.profile is any-of, so picking
   the first URL would reject instances valid against the others -- and neither
   are primitive codes, which in CDA carry value-domain profiles (cs-simple,
   bl-simple, st-simple) that must not rewrite the core datatypes. A canonical
   no package in the run defines degrades to the base type and reports through
   `*unresolved-profiles*`.

   Narrowing is additionally withheld at an optional, unsliced child pointed at
   a profile that makes a direct child mandatory; see `honor-at-use-site?`."
  false)

(def ^:dynamic *profiles-raising-child-requirement*
  "Canonical URLs, `|version` pin stripped, of profiles that make a direct child
   mandatory which their base type leaves optional.

   Supplied by the driver, and it has to be: `narrowed-child-profile-kw` is
   forbidden to consult the target schema, because the CCD references sections
   generated later in the run and at emission time the target does not exist
   yet. The driver holds every planned StructureDefinition before generation
   starts, so it can answer for a profile the generator may not have written.

   Empty means never withhold, which is the behaviour before this rule existed."
  #{})

(def ^:dynamic *suppressed-narrowings*
  "Optional atom collecting the sites where a resolvable `type.profile` was NOT
   honored because of `honor-at-use-site?`.

   `*unresolved-profiles*` reports a narrowing that could not happen; this
   reports one that deliberately did not. Both are otherwise invisible in the
   emitted schema, which simply carries the base type."
  nil)

(def ^:dynamic *current-definition*
  "URL of the StructureDefinition being processed, for diagnostics."
  nil)

(def ^:dynamic *discriminator-dispatch-fn*
  "Driver hook for profile and type slicing discriminators.

   FHIR defines profile discrimination as validating the instance against each
   candidate profile, which no dispatch fn can do. How a profile or a type is
   recognised from an instance is a property of the serialization and the IG,
   not of FHIR: CDA marks profiles with templateId and types with xsi:type,
   while FHIR resources use meta.profile. The generator therefore refuses to
   guess and asks a driver instead.

   Called with {:type <\"profile\"|\"type\">
                :path <get-in path to the discriminated child, or nil for $this>
                :discriminator <raw discriminator map>
                :arms [{:dispatch-value _ :slice-name _ :profiles _} ...]
                       in slice order
                :base-sch <the schema being sliced>}

   In a multi-discriminator group each arm's :dispatch-value is this
   discriminator's positional component; when extraction failed entirely for an
   arm the stored value (a slice-name keyword) is passed whole and cannot be
   decomposed, so a hook that does not recognise it should decline.

   For a profile discriminator :profiles carries EVERY type.profile canonical
   declared at this discriminator's position, in declared order, or nil when
   unavailable. type.profile is any-of, so a conformant instance may claim any
   one of them while the arm key stays the first -- a hook that recognises only
   the arm key would default every instance claiming one of the others. It is
   nil for non-profile discriminators.

   Returns a FORM evaluating to (fn [m] ...) yielding one of :arms'
   dispatch-values, or nil to decline. Declining drops this discriminator from
   the dispatch AND from the arm keys together: the group falls back to
   whatever its remaining discriminators can still distinguish, and keeps its
   base schema with no :multi when nothing is left or the surviving keys no
   longer tell the arms apart."
  nil)

(def ^:dynamic *discriminator-claims-fn*
  "Optional companion of `*discriminator-dispatch-fn*` for slice counts. Called
   with the same map, it returns a FORM evaluating to (fn [m] #{...}): EVERY
   one of :arms' dispatch-values the occurrence `m` claims at this profile or
   type discriminator, not only the first the dispatch picks. A CDA section may
   claim several templates at once, so it matches several slices; FHIR counts
   the occurrences that match a slice. Nil (or a nil result) makes the count
   fall back to comparing the dispatch's value with the arm's.
   See doc/inherited-slices-and-slice-counts.md, Round 2."
  nil)

(def ^:dynamic *count-soft-discriminator-fn*
  "Optional predicate of {:element-id :path :type}, the sliced element's id and one
   value or pattern discriminator of its slicing. True marks the discriminator
   SOFT for slice counts: an occurrence that agrees with a slice on every other
   discriminator but not on a soft one is a version drift of that slice. Drift
   counts, as one occurrence, only when no occurrence of the field matches the
   slice exactly, so a field carrying a template once unversioned and once
   versioned still counts the versioned claim alone, and a field carrying only a
   revision the slice does not pin is not rejected for it. Routing is not
   affected. Nil (the default) softens nothing.
   See doc/inherited-slices-and-slice-counts.md, Round 2 (drift)."
  nil)

(def ^:dynamic *rebuild-inherited-slicings*
  "When true, a derived profile that restates or adds a slice of a slicing its
   base declared rebuilds that slicing's :multi from the base's record of it
   (`*slicings*`), instead of merging an arm keyed by what the derived
   differential alone can say.

   Off by default, so a package generated without a driver that opts in (r4b,
   uscore8) keeps byte-identical output. See
   doc/inherited-slices-and-slice-counts.md section 3."
  false)

(def ^:dynamic *compile-slice-counts*
  "When true, a sliced repeating field whose slices carry a minimum above 0 or a
   numeric maximum compiles to a counted :and: the :sequential of :multi arms
   plus one :fn per counted slice, so an instance with too few or too many
   occurrences of a slice is rejected, not only routed. The sliced element's
   own `min`/`max` are not counted.

   Requires `*rebuild-inherited-slicings*`: a derived profile must rebuild a
   counted field from its record, never merge an arm into it. Off by default,
   so a package generated without a driver that opts in keeps byte-identical
   output. See doc/inherited-slices-and-slice-counts.md section 5."
  false)

(def ^:dynamic *slice-minimum-optional-field-fn*
  "Optional predicate of {:element-id}, the sliced element's id. True keeps the
   field optional although `*compile-slice-counts*` counts a slice with a
   minimum above 0, which otherwise makes the field a required key. The counts
   still apply whenever the field is present, so an occurrence list that lacks a
   mandatory slice is rejected; only an absent field is let through. This is
   for a profile whose slice minimums hold under a condition on the parent that
   the definitions cannot state, such as a section whose entries may be omitted
   when the section itself carries a null flavor. Nil (the default) keeps every
   counted minimum required. See doc/inherited-slices-and-slice-counts.md
   section 14."
  nil)

(def ^:dynamic *max-on-sequence*
  "When true, a profile that narrows the numeric `max` of a field that already
   repeats puts `{:max n}` on the field's :sequential, so an instance with more
   occurrences is rejected. Without it the max lands on the item schema, where
   it constrains nothing (a `max` on a map) or the item's length (a `max` on a
   string), and a second occurrence passes.

   Off by default, so a package generated without a driver that opts in keeps
   byte-identical output. See doc/inherited-slices-and-slice-counts.md
   section 12."
  false)

(def ^:dynamic *primitive-pattern-as-fixed*
  "When true, a scalar `pattern*` value (patternString, patternCode, ...)
   compiles like a `fixed*` value, to an `:enum` of one: on a primitive type a
   pattern requires exactly that value. Without it the pattern is left out and
   any value passes, so a templateId whose `@extension` is pinned by
   patternString accepts another version. A complex pattern (a map, such as
   patternCodeableConcept) is still not compiled.

   It may also be a function of the ElementDefinition, true for the elements
   whose scalar pattern compiles: a package can state SHOULD or MAY text as a
   pattern, and a driver then enforces only the patterns it trusts.

   Off by default, so a package generated without a driver that opts in keeps
   byte-identical output. See doc/inherited-slices-and-slice-counts.md
   section 13."
  false)

(def ^:dynamic *honor-slice-root-profile*
  "When true, the use-site gate (`honor-at-use-site?`) keeps the narrowing at a
   slice whose own element states the profile (`Observation.participant:
   facility-location` typed FacilityLocation), as it already does for a child
   hanging off a slice arm. An instance reaches the arm only through its
   slicing's dispatch, and every member of a slice has to conform to the
   slice's type profile, so the profile's demands are the instance's own claim.
   Without it an optional slice root (`min` 0) whose profile raises a child
   requirement keeps the base type, and the template is never applied: a
   templateId with the wrong `@extension` passes.

   Off by default, so a package generated without a driver that opts in keeps
   byte-identical output. C-CDA states the arm's profile on the slice's child,
   never on the slice, so it would not change C-CDA output either. See
   doc/inherited-slices-and-slice-counts.md section 13."
  false)

(def ^:dynamic *slicings*
  "While `*rebuild-inherited-slicings*` is on: an atom of {sliced-element-id
   record} for the definition being generated, seeded from its base's
   `:slicings` entry so records chain down a derivation like `:shape` does.

   The key is the snapshot element id (enclosing slice names included) because
   ids agree across a derivation, while the accumulator keys the walk uses mean
   something only inside one level. Nil when the gate is off."
  nil)

(def ^:dynamic *live-base-sch*
  "A delay of the compiled schema of the definition's base, bound beside
   `*slicings*`. Below the root the walk holds the core type of the element it
   is descending into, not the base's live schema, so the inherited arm a
   nested slice constrains is reached from here by element id."
  nil)

(def ^:dynamic *uncompiled-slices*
  "Optional atom collecting {:definition :element :slice :reason} for slices the
   inherited-slicing rebuild could not honor, so a change in scope shows in a
   driver's run output rather than only in a regeneration diff."
  nil)

;; ---------------------------------------------------------------------------
;; Canonical resolution
;;
;; FHIR does not define a normative algorithm for this; the one validators and
;; servers converge on is: find the package holding the referencing resource,
;; take its transitive dependency closure, collect every resource in that closure
;; whose url matches, and pick one deterministically. HL7's own guidance is that
;; leaving this to runtime "has proven too difficult for implementers" and that
;; authors should pin instead -- which is what the index does, at plan time.
;; ---------------------------------------------------------------------------

(defn- pin-target-package
  "Which package does a `|version` pin name, when no candidate publishes that
   version outright?

   The pin is a Resource.version, and for an HL7 IG that is normally the package
   version, so the referencing package's declared dependency at that version
   identifies the package meant. This run may have supplied a different version
   of it than was declared -- xver declares hl7.fhir.uv.extensions.r4 5.2.0 while
   the pipeline builds 5.3.0-ballot-tc1 -- and resolving to the substitute is the
   whole point: no resource anywhere publishes 5.2.0, so an exact match can never
   succeed."
  [package pin]
  (when (and pin package)
    (some (fn [[dep-id dep-version]]
            (when (= pin dep-version)
              (get (:dependency-run-ids package) dep-id dep-id)))
          (:dependencies package))))

(defn- sole-kw
  "The one keyword `entries` agree on, or nil when they name none or several."
  [entries]
  (let [kws (into #{} (map :kw) entries)]
    (when (= 1 (count kws))
      (first kws))))

(defn resolve-in-package
  "Resolve a canonical referenced from `package` against `index`.

   In order:
     1. a candidate publishing exactly the pinned version;
     2. the candidate from the package that pin names, found through the
        referencing package's declared dependencies, which covers a pin the run
        cannot satisfy verbatim because it substituted a different version
        (xver pins hl7.fhir.uv.extensions.r4 at 5.2.0; the run builds
        5.3.0-ballot-tc1);
     3. the package's override for the canonical -- a decision made by hand for
        a reference the closure leaves ambiguous, so it never outranks a pin;
     4. the only candidate in the package's dependency closure.

   Returns {:kw k :by <rule>} on success, otherwise a map saying why not:
   {:missing true} when no package in the run defines the canonical,
   {:ambiguous candidates} when several packages in the closure do,
   {:outside-closure candidates} when only packages the referrer does not depend
   on do, and {:bad-override version :candidates candidates} when the override
   names no single visible candidate.

   Pure, so the plan-time check (`gen/check-references`) and the walk answer
   every reference the same way."
  [index package ^String canonical]
  (let [base     (strip-canonical-version canonical)
        pin      (canonical-version canonical)
        entries  (get index base)
        closure  (:closure package)
        visible  (if closure
                   (filterv #(contains? closure (:pkg-id %)) entries)
                   entries)
        override (get (:overrides package) base)
        summary  #(mapv (fn [e] (select-keys e [:pkg-id :version])) %)]
    (if (empty? entries)
      {:missing true}
      (let [pinned  (when pin (sole-kw (filter #(= pin (:version %)) entries)))
            pin-pkg (pin-target-package package pin)
            via-pin (when pin-pkg (sole-kw (filter #(= pin-pkg (:pkg-id %)) entries)))
            in-cl   (sole-kw visible)]
        (cond
          pinned        {:kw pinned :by :pin}
          via-pin       {:kw via-pin :by :pin-dependency}
          override      (if-let [k (sole-kw (filter #(= override (:version %)) visible))]
                          {:kw k :by :override}
                          {:bad-override override :candidates (summary visible)})
          in-cl         {:kw in-cl :by :closure}
          (seq visible) {:ambiguous (summary visible)}
          :else         {:outside-closure (summary entries)})))))

(defn resolve-canonical-kw
  "Resolve a canonical URL to the schema keyword of the StructureDefinition that
   defines it, for the package being generated (`resolve-in-package`).

   nil when no index is bound or no package in the run defines the canonical;
   throws ::unresolvable-canonical when the run defines it but the rules cannot
   choose one definition. Never guesses: a guessed keyword is valid-looking
   output that names the wrong schema."
  [^String canonical]
  (when *canonical-index*
    (let [r (resolve-in-package *canonical-index* *current-package* canonical)]
      (cond
        (:kw r)      (:kw r)
        (:missing r) nil
        :else        (throw (ex-info (str "cannot resolve canonical " canonical
                                          " from " (or (:id *current-package*) "the run")
                                          ": " (pr-str (dissoc r :missing)))
                                     (assoc r
                                            :type ::unresolvable-canonical
                                            :canonical canonical
                                            :package (:id *current-package*)
                                            :definition *current-definition*)))))))

(declare resolve-malli-sch)

(defn- unindexed-kw
  "The keyword for a canonical no package in the run defines, which the walk can
   still meet when a driver seeds schemas outside the index -- the CDA driver
   seeds FHIR Base, string and Element at each CDA version.

   Tries the keyword at each of `versions` in order and takes the first schema
   that actually exists; throws ::unresolvable-canonical when none does, since a
   keyword nothing defines makes the generated file fail to load."
  [^String canonical versions]
  (let [kws (into [] (comp (remove nil?) (distinct) (map #(uri->kw2 canonical %))) versions)]
    (or (first (filter #(or (contains? @*schema-atom* %)
                            (some? (resolve-malli-sch %)))
                       kws))
        (throw (ex-info (str "no schema for canonical " canonical
                             ": the run defines it nowhere and no seeded schema matches")
                        {:type       ::unresolvable-canonical
                         :canonical  canonical
                         :tried      kws
                         :package    (:id *current-package*)
                         :definition *current-definition*})))))

(defn kw->base-fn-name
  "Derive a base function name from a schema keyword.
   E.g. :org.hl7.fhir.StructureDefinition.Element/v4-3-0 → \"base-Element\""
  [k]
  (str "base-" (last (str/split (namespace k) #"\."))))

(defn kw->base-fn-form
  "Generate a (base-Type) call form for a schema keyword, registering it
   in *base-refs* for later emission as a defn."
  [k]
  (let [fn-name (kw->base-fn-name k)]
    (when *base-refs*
      (swap! *base-refs* assoc fn-name k))
    (list (symbol fn-name))))

(defn- url-type-code?
  "True when element type code is a full StructureDefinition (or similar) URL."
  [code]
  (and (string? code)
       (or (str/starts-with? code "http://")
           (str/starts-with? code "https://"))))

(def ^:private core-sd-prefix "http://hl7.org/fhir/StructureDefinition/")

(defn- type-code->canonical
  "The canonical a type code names: a URL as is, a short FHIR code (\"Element\",
   \"CodeableConcept\") under the core StructureDefinition prefix."
  [code]
  (if (url-type-code? code) code (str core-sd-prefix code)))

(defn- legacy-type-code-kw
  "How a type code resolved before the canonical index existed, kept for drivers
   that bind no index: the keyword at the referencing definition's version when
   the atom has it, else the first atom entry sharing the type name, else that
   keyword anyway."
  [code version]
  (if (url-type-code? code)
    (let [kw (uri->kw2 code version)]
      (or (when (contains? @*schema-atom* kw) kw)
          (first (filter #(= (kw->type-name %) (kw->type-name kw)) (keys @*schema-atom*)))
          kw))
    (lookup-kw @*schema-atom* (munge-ns (str/replace code "." "-")) base-ns-prefix version)))

(defn- lookup-schema-kw
  "The schema keyword for a declared type code.

   With an index bound the code resolves as a canonical (`resolve-canonical-kw`);
   one the run defines nowhere must name a schema the driver seeded at the
   referencing definition's version (`unindexed-kw`). Without one it resolves the
   pre-index way (`legacy-type-code-kw`).

   `fallback-version` feeds only those two fallbacks and defaults to the
   referencing definition's own version."
  ([code]
   (lookup-schema-kw code (:version *referencing-definition*)))
  ([code fallback-version]
   (if *canonical-index*
     (let [canonical (type-code->canonical code)]
       (or (resolve-canonical-kw canonical)
           (unindexed-kw canonical [fallback-version])))
     (legacy-type-code-kw code fallback-version))))

(def ^:private xml-choice-group-url
  "http://hl7.org/fhir/tools/StructureDefinition/xml-choice-group")

(def ^:private xml-name-url
  "http://hl7.org/fhir/tools/StructureDefinition/xml-name")

(def ^:private xml-namespace-url
  "http://hl7.org/fhir/tools/StructureDefinition/xml-namespace")

(defn representation-props
  "Map ElementDefinition.representation codes to malli entry properties.

  FHIR and CDA use the same codes on ElementDefinition:
    xmlAttr  — attribute on the parent element
    xmlText  — character data / simple content
    typeAttr — xsi:type (or equivalent) type discriminator
    xhtml    — xhtml content (Narrative)

  Also detects the tools xml-choice-group extension (CDA AD.item / PN.item),
  and the xml-name / xml-namespace overrides that decouple an element's key
  from its wire name — CDA `Observation.sdtcCategory` writes as
  `sdtc:category`, and nothing but these extensions says so."
  [{:keys [representation extension] :as _main-attr}]
  (let [reps (set (map name (or representation [])))
        ext-value (fn [url k]
                    (some (fn [x] (when (= url (:url x)) (get x k))) (or extension [])))
        choice? (some (fn [x]
                        (and (= xml-choice-group-url (:url x))
                             (true? (or (:valueBoolean x)
                                        (get-in x [:valueBoolean])
                                        (:value x)))))
                      (or extension []))
        xml-name (ext-value xml-name-url :valueString)
        xml-ns (ext-value xml-namespace-url :valueUri)]
    (cond-> {}
      (contains? reps "xmlAttr") (assoc :xml/attr true)
      (contains? reps "xmlText") (assoc :xml/text true)
      (contains? reps "typeAttr") (assoc :xml/type-attr true)
      (contains? reps "xhtml") (assoc :xml/xhtml true)
      ;; Preserve raw codes for tooling that wants the FHIR set
      (seq reps) (assoc :fhir/representation (vec (sort reps)))
      choice? (assoc :xml/choice-group true)
      xml-name (assoc :xml/name xml-name)
      xml-ns (assoc :xml/namespace xml-ns))))

(def ^:private wire-position-prop-keys
  "Properties that say where a value sits on the wire, and whether it may be
   absent — as opposed to what it is allowed to contain."
  [:xml/attr :xml/text :xml/type-attr :xml/xhtml :xml/choice-group
   :xml/name :xml/namespace :fhir/representation :optional])

(defn- fixed-value-props
  "Entry properties to keep once an element's value is pinned to a constant.

  A fixed value fixes the CONTENT, not the wire position: `Section.classCode`
  is still an attribute and `ST.mediaType` is still optional, and dropping that
  leaves an XML serializer writing a fixed attribute as a child element. The
  rest — binding, definition, short — is noise next to an `:enum` of one."
  [props]
  (not-empty (select-keys props wire-position-prop-keys)))

(defn- entry-props-to-merge
  "The properties an entry should carry, given whether its value is fixed."
  [props fixed-enum?]
  (if fixed-enum?
    (fixed-value-props props)
    (not-empty props)))

(defn- requiring-resolve-registry
  "A malli registry that resolves schema keywords by requiring-resolve of
   their staging namespace sch var, falling back to the staging FHIR primitives
   registry (which uses lazy-ref for :ref to tolerate forward references)."
  []
  {:registry (mr/composite-registry
              (mr/registry staging-fhir-registry)
              (reify mr/Registry
                (-schema [_ kw]
                  (when (qualified-keyword? kw)
                    (some-> (kw->sch-sym kw) requiring-resolve var-get)))
                (-schemas [_] {})))})

(defn- lr-key->def-name
  "Convert a local-registry key like \"#Bundle.link\" to a def name like \"Bundle-link\".
   Mirrors com.breezeehr.fhir-schema-gen/lr-key->def-name; duplicated here to avoid
   a circular require."
  [lr-key]
  (str/replace lr-key #"[#.]" {"#" "" "." "-"}))

(defn- requiring-resolve-local-def
  "Look up the var that backs a local-registry entry by requiring-resolving the
   parent namespace's emitted def. Returns the dereffed value, or nil if the var
   is not (yet) available."
  [source-kw lr-key]
  (try
    (let [def-sym (symbol (str (kw->ns-sym source-kw)) (lr-key->def-name lr-key))]
      (some-> (requiring-resolve def-sym) var-get))
    (catch Exception _ nil)))

(defn- resolve-local-registry-schemas
  "Build a malli-compatible registry map from local-registry entries.
   Prefers a live `requiring-resolve` of the parent namespace's emitted def, since
   the in-memory `:sch` snapshot in a local-registry entry is unreliable -- the
   patcher accumulates field changes onto `:form` without mirroring them onto
   `:sch`, so the cached schema can be stale (e.g., bare BackboneElement instead
   of a fully populated Questionnaire.item). Falls back to the stored `:sch` when
   the parent file hasn't been written yet."
  [local-reg]
  (into {}
        (map (fn [[k entry]]
               [k (case (:type entry)
                    :own (:sch entry)
                    :ref (or (requiring-resolve-local-def (:source-kw entry) k)
                             (let [src-lr (:local-registry (get @*schema-atom* (:source-kw entry)))]
                               (:sch (get src-lr k)))))]))
        local-reg))

(defn resolve-malli-sch
  "Resolve a schema keyword to its compiled malli schema.
   Tries requiring-resolve first (gets the fully-compiled schema from staging).
   Falls back to the in-memory schema-atom :sch for forward references that
   haven't been staged yet (e.g. within the same processing wave)."
  [kw]
  (or (when-let [v (try (requiring-resolve (kw->sch-sym kw)) (catch Exception _ nil))]
        (let [local-reg (some-> *schema-atom* deref (get kw) :local-registry)
              opts (cond-> (requiring-resolve-registry)
                     local-reg
                     (update :registry
                             #(mr/composite-registry % (mr/registry (resolve-local-registry-schemas local-reg)))))]
          (-> (var-get v)
              (m/schema opts)
              m/deref)))
      (some-> *schema-atom* deref (get kw) :sch)))

;; ---------------------------------------------------------------------------
;; FHIR primitives map
;; ---------------------------------------------------------------------------

(def fhir-primitives
  {"string"       [:string {:fhir/primitive "string"}]
   "markdown"     [:string {:fhir/primitive "markdown"}]
   ;; FHIR date/dateTime allow partial precision (YYYY, YYYY-MM). The :or branches
   ;; are ordered shortest-precision-first so decode resolves year -> year-month ->
   ;; date (-> dateTime), preserving the original precision as Year/YearMonth/etc.
   "date"         [:or {:fhir/primitive "date"} :time/year :time/year-month :time/local-date]
   "url"          [:string {:fhir/primitive "url"}]
   "integer"      [:int {:fhir/primitive "integer"}]
   "base64Binary" [:string {:fhir/primitive "base64Binary"}]
   "instant"      [:or {:fhir/primitive "instant"} :time/offset-date-time :time/instant]
   "xhtml"        [:string {:fhir/primitive "xhtml"}]
   "uuid"         [:uuid {:fhir/primitive "uuid"}]
   "id"           [:string {:fhir/primitive "id"}]
   "unsignedInt"  [:int {:fhir/primitive "unsignedInt" :min 0}]
   "canonical"    [:string {:fhir/primitive "canonical"}]
   "code"         [:string {:fhir/primitive "code"}]
   "oid"          [:string {:fhir/primitive "oid"}]
   "boolean"      [:boolean {:fhir/primitive "boolean"}]
   "time"         [:time/local-time {:fhir/primitive "time"}]
   "dateTime"     [:or {:fhir/primitive "dateTime"} :time/year :time/year-month :time/local-date :time/offset-date-time :time/instant]
   "uri"          [:string {:fhir/primitive "uri"}]
   "decimal"      [:decimal {:fhir/primitive "decimal"}]
   "positiveInt"  [:int {:fhir/primitive "positiveInt" :min 1}]})

;; ---------------------------------------------------------------------------
;; Schema resolution
;; ---------------------------------------------------------------------------

(defn- slice-arm-child?
  "Does this element hang directly off a slice arm?

   `structure-definition->patch` builds the path vector by splitting an
   ElementDefinition's `:id`, not its `:path`, so a slice survives in it as a
   `component:allergies` segment. C-CDA never states the arm's profile on the
   slice itself: it states it on the slice's child, and the child's own
   `sliceName` is absent -- the profile lives on
   `component:allergies.section`, not on `component:allergies`. The colon to
   look for is therefore on the segment directly above this element, and testing
   `sliceName` here would find nothing at all: it is nil at every one of the 622
   narrowing sites in the two CDA packages."
  [path]
  (let [n (count path)]
    (boolean (and (>= n 2)
                  (string? (nth path (- n 2)))
                  (str/includes? (nth path (- n 2)) ":")))))

(defn- honor-at-use-site?
  "Can every instance that reaches this element satisfy a hard ref to
   `canonical`?

   C-CDA composes a SHOULD-shaped slot out of a SHALL-shaped profile, and where
   it does, honoring the profile rejects documents the IG's own prose permits.
   It declares `Observation.author 0..*` and points the type at
   AuthorParticipation, which makes `templateId` 1..1. The sentence C-CDA writes
   is `SHOULD contain zero or more [0..*] Author Participation (CONF:1198-31147)`;
   the schema a ref installs there says `whatever author you write SHALL carry
   that templateId`. A conformant document that records a plain CDA author --
   which the SHOULD explicitly allows, and which C-CDA marks only with a
   warning-severity `should-author` invariant -- then fails to parse. Keeping the
   base type at those slots is the only reading that admits both halves of the
   sentence.

   Three shapes keep the narrowing, and each is load-bearing at the measured
   scale of the two CDA packages:

     - The child is mandatory (`min` >= 1), 553 of the 622 sites. The instance
       has to supply the element, so the profile is not adding a requirement;
       it is the only thing saying what the required element must look like.

     - The child hangs off a slice arm. That arm is reached only through the
       templateId `:multi` dispatch, so an instance lands there by claiming the
       template, and the profile's demands are the instance's own claim. This is
       the narrowing the flag exists for -- `component:allergies.section`,
       `entryRelationship:goal.observation` -- and without this clause three
       optional entry arms (EntryReference, GoalObservation,
       SpecimenConditionObservation) collapse onto their slicing's default.

     - The profile adds no requirement its base type lacks. The US Realm
       datatype refinements -- USRealmAddress over AD, USRealmDateTime over TS,
       USRealmDateTimeInterval over IVL-TS, the two name refinements over PN --
       constrain vocabulary and format without making any direct child
       mandatory, so an instance the base accepted the profile accepts too.
       Without this clause 25 further optional sites lose a real refinement for
       no benefit.

   An unknown `min` keeps the narrowing. The gate subtracts only on positive
   evidence, so a caller holding no ElementDefinition (the xsi:type union arms),
   a definition shipped without a snapshot, or a driver that supplies no raising
   set all behave exactly as they did before this rule existed."
  [canonical {use-min :min use-path :path :as use-site}]
  (or (nil? use-site)
      (nil? use-min)
      (>= use-min 1)
      (slice-arm-child? use-path)
      (and *honor-slice-root-profile*
           (let [seg (last use-path)] (and (string? seg) (str/includes? seg ":"))))
      (not (contains? *profiles-raising-child-requirement*
                      (strip-canonical-version canonical)))))

(defn- legacy-profile-kw
  "How a profile canonical resolved before the canonical index existed, kept for
   drivers that bind no index: the first atom entry sharing the profile's name,
   else the keyword at the referencing definition's version."
  [canonical version]
  (let [profile-name (munge-ns (str/replace (last (str/split (strip-canonical-version canonical) #"/"))
                                            "." "-"))]
    (or (first (filter #(= (kw->type-name %) profile-name) (keys @*schema-atom*)))
        (uri->kw2 canonical version))))

(defn- profile-canonical-kw
  "The schema keyword a `type.profile` canonical names, or nil when no schema
   will exist for it: the run defines it nowhere (planned with :skip-missing),
   or, without an index, the guessed keyword names nothing.

   A forward reference counts as existing when the index promises it
   (`*known-canonical-kws*`)."
  [canonical]
  (let [kw (if *canonical-index*
             (resolve-canonical-kw canonical)
             (legacy-profile-kw canonical (:version *referencing-definition*)))]
    (when (and kw (or (contains? @*schema-atom* kw)
                      (contains? *known-canonical-kws* kw)
                      (some? (resolve-malli-sch kw))))
      kw)))

(defn- narrowed-child-profile-kw
  "The schema keyword a non-slice child's single `type.profile` names, or nil to
   keep the declared base type.

   A profile on a child element is a real constraint -- C-CDA states the section
   a document component must conform to on `component:allergies.section`, not on
   the slice above it -- so refing the base type there loses every arm's
   narrowing and leaves the slices indistinguishable from the default.

   nil is returned, and the base type kept, whenever narrowing would be wrong or
   unsafe: the feature is gated off, the type lists several profiles (any-of, so
   the first URL would reject instances valid against the rest), the use site
   cannot satisfy the profile (`honor-at-use-site?`), or the canonical resolves
   to a definition no package in the run supplies. The last two cases are
   reported -- through `*suppressed-narrowings*` and `*unresolved-profiles*`
   respectively -- rather than emitted, since a dangling keyword makes the
   generated file fail to load and a silently withheld narrowing is invisible in
   the output, which simply carries the base type.

   Resolution deliberately consults only the declared canonical and the index,
   never the target schema: the CCD references sections generated later in the
   run, so at emission time the target does not exist yet. That is also why the
   use-site gate asks a driver-supplied set rather than reading the target's own
   cardinalities here."
  [{:keys [profile]} base-kw use-site]
  (when (and *honor-child-type-profile*
             (= 1 (count profile)))
    (let [canonical (first profile)]
      (if-not (honor-at-use-site? canonical use-site)
        (do (when *suppressed-narrowings*
              (swap! *suppressed-narrowings* conj
                     {:profile canonical
                      :from *current-definition*
                      :at (:path use-site)
                      :degraded-to base-kw}))
            nil)
        (or (profile-canonical-kw canonical)
            (do (when *unresolved-profiles*
                  (swap! *unresolved-profiles* conj
                         {:profile canonical
                          :from *current-definition*
                          :degraded-to base-kw}))
                nil))))))

(defn reference-canonicals
  "Every canonical the walk will resolve for StructureDefinition `sd`, as
   [kind canonical] with kind :base, :type-code or :profile.

   Mirrors what the walk looks up: the baseDefinition, and each differential
   element's type codes and type profiles, skipping the codes `prim-or-ref`
   answers without a lookup (FHIR primitives, Resource, FHIRPath System types).
   The literal Element the walk also resolves is added by the caller, once per
   package. `gen/check-references` resolves these at plan time so an ambiguity
   stops the run before anything is generated."
  [sd]
  (concat
   (when-let [b (:baseDefinition sd)] [[:base b]])
   (for [el (get-in sd [:differential :element])
         t  (:type el)
         r  (concat
             (let [c (:code t)]
               (when (and c
                          (not (fhir-primitives c))
                          (not= "Resource" c)
                          (not (str/starts-with? c "http://hl7.org/fhirpath/System.")))
                 [[:type-code (type-code->canonical c)]]))
             (map (fn [p] [:profile p]) (:profile t)))]
     r)))

(defn prim-or-ref
  "The value schema for a declared type: a primitive inline, anything else a
   `[:lazy-ref ...]`.

   `use-site` is {:min <effective min> :path <id segments>} for the element
   whose type this is, and only `narrowed-child-profile-kw` reads it. nil means
   the caller holds no ElementDefinition -- `type-union-form` builds its arms
   from the type list alone -- and narrowing then proceeds ungated, as it did
   before the use-site rule existed. A polymorphic slot's arms are xsi:type
   dispatched, so they are self-consistent the same way a slice arm is."
  ([acc attr-type]
   (prim-or-ref acc attr-type nil))
  ([acc {:keys [code] :as attr-type} use-site]
   (if (nil? code)
     acc
     (let [[sch primitive?]
           (if-some [prim-sch (fhir-primitives code)]
             [prim-sch true]
             [(case code
                "http://hl7.org/fhirpath/System.String" :string
                "Resource" [:map {:short "Any Resource" :resourceType "Resource"}]
                (let [base-kw (lookup-schema-kw code)
                      kw (or (narrowed-child-profile-kw attr-type base-kw use-site)
                             base-kw)]
                  (swap! *references-atom* conj kw)
                  [:lazy-ref kw]))
              false])]
       (cond-> (assoc acc
                      :sch sch
                      :form [(m/form sch external-registry)])
         primitive? (assoc :primitive? true))))))

;; ---------------------------------------------------------------------------
;; Polymorphic slots discriminated by xsi:type
;;
;; FHIR spells a choice element `value[x]` and gives each declared type its own
;; key. A logical model of an XML schema -- CDA is the one in use here -- keeps
;; ONE element name and has the instance name its datatype in `xsi:type`. Both
;; arrive as an ElementDefinition whose `type` lists several entries, so the id
;; is what tells them apart: `[x]` present means per-type keys, absent means one
;; key holding a choice.
;; ---------------------------------------------------------------------------

(defn- type-code->xsi-name
  "The name an instance writes in `xsi:type` for a declared type code.

   A StructureDefinition id spells an interval `IVL-TS` where the XML datatype
   name spells it `IVL_TS`. Derived from the type code's URL rather than from
   the element id, because HL7 uses both spellings in ids: SXPR-TS's own
   snapshot reads `SXPR_TS.comp` while its canonical URL reads `SXPR-TS`."
  [code]
  (when (string? code)
    (str/replace (peek (str/split code #"/")) "-" "_")))

(def ^:private xsi-type-dispatch-form
  "The `:multi` dispatch for a polymorphic slot, as a FORM rather than a value:
   generated namespaces are printed to a file and read back, so this cannot be a
   closure, and it may name nothing a generated namespace does not require.

   The claim is recorded verbatim by the serde, so it can carry a namespace
   prefix; strip one the way a type resolver does, or a prefixed claim would
   never reach its arm. A value stating no type dispatches nil, which is what
   makes the `::m/default` arm the declared-type arm."
  '(fn [m]
     (let [t (:xsi/type m)]
       (when (string? t)
         (let [i (count (take-while (fn [c] (not= \: c)) t))]
           (if (< i (count t)) (subs t (inc i)) t))))))

(defn- type-union-form
  "One key for a polymorphic slot: an ordered `:multi` over the declared types,
   dispatched on the `xsi:type` the instance states, with the FIRST declared
   type as the `::m/default` arm.

   One key and not one per type: an instance writes differently-typed siblings
   under the same element name, so the document order between them lives in the
   sequence under that one key and per-type buckets would lose it.

   The arms stay in declaration order, and the default arm repeats the first
   type rather than referring to it, so a consumer that reads only the arm list
   still sees every type the element declares."
  [{types ::type-union}]
  (when (> (count types) 1)
    (let [arm (fn [t] (first (:form (prim-or-ref {:sch nil :form []} t))))
          entries (into [] (keep (fn [t]
                                   (when-let [f (arm t)]
                                     [(type-code->xsi-name (:code t)) f])))
                        types)]
      (when (> (count entries) 1)
        (into [:multi {:dispatch xsi-type-dispatch-form
                       :xml/type-union true}]
              (conj entries [:malli.core/default (arm (first types))]))))))

(declare element-definition->attribute)

(defn counted-sequential
  "The :sequential of a counted field -- an :and carrying `:fhir/slice-counts`,
   which `*compile-slice-counts*` emits around a sliced repeating field -- else
   nil. The :sequential is always child 0, so every walk that reads a field's
   shape looks through the :and with this one test. Callers outside this
   namespace (the XML serde, the wire view) restate it in two lines instead of
   calling in."
  [sch]
  (when (and sch (= :and (m/type sch)) (:fhir/slice-counts (m/properties sch)))
    (mu/get sch 0)))

(defn unwrap-sequential
  "Strip the collection wrapper off a repeating field to get the element schema.
   A repeating primitive is [:sequential [:maybe prim]] -- the :maybe holds the
   place of an occurrence that carries only id/extensions -- so step through it
   too and callers keep seeing the primitive itself. A counted field is looked
   through to its :sequential first."
  [sch]
  (if sch
    (let [sch (or (counted-sequential sch) sch)]
      (case (m/type sch)
        :sequential (let [inner (mu/get sch 0)]
                      (if (and inner (= :maybe (m/type inner)))
                        (mu/get inner 0)
                        inner))
        sch))
    sch))


;; ---------------------------------------------------------------------------
;; Element patch dispatch
;; ---------------------------------------------------------------------------

(declare compute-element-patch)

(defn- group-sub-elements
  "Group sub-elements one level below main-path into [group-path items] pairs.
   Groups are ordered so a base field is processed before its slices, matching
   structure-definition->patch. Slices depend on the base having registered
   :pending-slicing first, and map iteration order does not guarantee that."
  [main-path sub-elements]
  (let [depth (inc (count main-path))
        base-name (fn [group-path]
                    (let [seg (or (peek group-path) "")
                          idx (str/index-of seg ":")]
                      (if idx (subs seg 0 idx) seg)))
        slice? (fn [group-path] (if (str/index-of (or (peek group-path) "") ":") 1 0))
        ordered (into []
                      (comp (remove #(-> % :path (= main-path)))
                            (map (fn [{:keys [path]}] (into [] (take depth) path)))
                            (distinct))
                      sub-elements)
        ;; Declaration order, except a base always precedes its own slices.
        rank (into {} (map-indexed (fn [i k] [k i])) ordered)
        base-rank (reduce (fn [m k] (update m (base-name k) (fnil min Long/MAX_VALUE) (rank k)))
                          {} ordered)
        grouped (reduce (fn [m {:keys [path] :as element}]
                          (update m (into [] (take depth) path) (fnil conj []) element))
                        {}
                        (remove #(-> % :path (= main-path)) sub-elements))]
    (mapv (fn [k] [k (grouped k)])
          (sort-by (juxt #(base-rank (base-name %)) slice? rank) ordered))))

;; ---------------------------------------------------------------------------
;; Slicing helpers
;; ---------------------------------------------------------------------------

(defn- ref-kw-from-sch
  "Extract the ref keyword from a schema, whether it's a vector like [:ref kw] or a schema object."
  [sch]
  (cond
    (and (vector? sch) (#{:ref :lazy-ref} (first sch)))
    (second sch)

    (and sch (not (vector? sch))
         (#{:ref :lazy-ref} (try (m/type sch) (catch Exception _ nil))))
    (first (m/children sch))

    :else nil))

(defn- resolve-ref-kw
  "Resolve a ref keyword to its compiled malli schema via requiring-resolve.

   A ref already names exactly one schema, so resolve that. Re-deriving it from
   the type name discards that -- `lookup-kw` is a first-match over hash-map key
   order, which returns an arbitrary entry among everything sharing the last
   namespace segment and changes answer as the atom grows. It stays as a fallback
   for a ref whose own version is not present, which is how the CDA driver's
   cross-version aliases were being found."
  [ref-kw]
  (when (keyword? ref-kw)
    (or (resolve-malli-sch ref-kw)
        (when-let [base (lookup-kw @*schema-atom* (kw->type-name ref-kw))]
          (resolve-malli-sch base)))))

(defn- resolve-sch-through-refs
  "Resolve a schema through refs to get the underlying schema. Returns sch unchanged if not a ref."
  [sch]
  (when sch
    (if-let [ref-kw (ref-kw-from-sch sch)]
      (resolve-ref-kw ref-kw)
      sch)))

(defn- discriminator-path->get-in-path
  [base-sch fhir-path]
  (when (and fhir-path (not= fhir-path "$this"))
    (let [segments (str/split fhir-path #"\.")]
      (loop [segs segments
             sch base-sch
             path []]
        (if (empty? segs)
          path
          (let [seg (first segs)
                k (keyword seg)
                raw-child (when sch
                            (try (mu/get sch k) (catch Exception _ nil)))
                child-sch (or raw-child
                              (when-let [resolved (resolve-sch-through-refs sch)]
                                (try (mu/get resolved k) (catch Exception _ nil))))
                child-sch (or (try (counted-sequential child-sch) (catch Exception _ nil))
                              child-sch)
                is-seq? (and child-sch
                             (try (= :sequential (m/type child-sch))
                                  (catch Exception _ false)))
                inner-raw (when is-seq?
                            (try (mu/get child-sch 0) (catch Exception _ nil)))
                seq-inner (when is-seq?
                            (or (resolve-sch-through-refs inner-raw) inner-raw))
                next-sch (if is-seq?
                           seq-inner
                           (or (resolve-sch-through-refs child-sch) child-sch))]
            (recur (rest segs)
                   next-sch
                   (if is-seq?
                     (conj path k 0)
                     (conj path k)))))))))

(defn- resolve-this-discriminator-path
  "For $this discriminators, determine the dispatch path from a slice's pattern.
   e.g. patternIdentifier: {system: ...} => [:system]"
  [slices]
  (when-let [first-slice (first slices)]
    ;; slices are maps with :this-path from extract-dispatch-value
    (:this-path first-slice)))

(defn- normalize-discriminators
  "Dedupe a slicing :discriminator list by [type path], keeping the first
   occurrence in declaration order. Both the arm-key side
   (extract-dispatch-value) and the dispatch side (make-dispatch-form) consume
   this one list, so their arities agree by construction.

   The dedupe is a structural guard, not a fix for observed data: a scan of the
   shipped CDA packages (differential and snapshot) finds no slicing group with
   a repeated [type path] pair, so it never fires today. Same path under two
   different types is NOT a duplicate and is deliberately kept -- CareTeamMemberAct
   Act.entryRelationship declares observation and act under both `profile` and
   `exists`, which are different questions about the same child. Collapsing
   those would silently drop a declared constraint from the dispatch key."
  [discriminators]
  (:out (reduce (fn [{:keys [seen] :as acc} d]
                  (let [k [(:type d) (:path d)]]
                    (if (contains? seen k)
                      acc
                      (-> acc (update :seen conj k) (update :out conj d)))))
                {:seen #{} :out []}
                discriminators)))

(defn- dispatch-component
  "One runtime-extraction component per normalized discriminator.
   Returns {:expr <form in terms of m>}, {:fn-form <(fn [m] ...) form>} for
   hook-supplied dispatch, or ::no-extraction when this discriminator cannot be
   evaluated against an instance -- which suppresses the whole :multi rather
   than emitting one whose dispatch no arm key can match."
  [idx n {disc-type :type disc-path :path :as disc} base-sch slices]
  (case disc-type
    ("profile" "type")
    (let [hook *discriminator-dispatch-fn*
          gpath (when (not= disc-path "$this")
                  (discriminator-path->get-in-path base-sch disc-path))
          arms (mapv (fn [{:keys [dispatch-value slice-name profile-candidates]}]
                       {:dispatch-value
                        (if (and (> n 1)
                                 (vector? dispatch-value)
                                 (= n (count dispatch-value)))
                          (nth dispatch-value idx)
                          dispatch-value)
                        :slice-name slice-name
                        ;; Full arity by construction (extract-dispatch-value
                        ;; maps over the same discriminator list), so the arity
                        ;; check only guards a slice recorded by another path.
                        :profiles (when (and (vector? profile-candidates)
                                             (= n (count profile-candidates)))
                                    (nth profile-candidates idx))})
                     slices)
          fn-form (when hook
                    (hook {:type disc-type
                           :path gpath
                           :discriminator disc
                           :arms arms
                           :base-sch base-sch}))]
      (if fn-form
        {:fn-form fn-form
         :kind :hook
         :claims-form (when-let [claims *discriminator-claims-fn*]
                        (claims {:type disc-type
                                 :path gpath
                                 :discriminator disc
                                 :arms arms
                                 :base-sch base-sch}))}
        ::no-extraction))

    "exists"
    (let [gpath (when (not= disc-path "$this")
                  (discriminator-path->get-in-path base-sch disc-path))]
      (if (seq gpath)
        {:expr `(~'some? (~'get-in ~'m ~(vec gpath)))
         :kind :exists
         :path (vec gpath)}
        ::no-extraction))

    ;; value, pattern, and unknown types -- unchanged extraction
    (let [gpath (if (= disc-path "$this")
                  (resolve-this-discriminator-path slices)
                  (discriminator-path->get-in-path base-sch disc-path))]
      (if (seq gpath)
        {:expr `(~'get-in ~'m ~(vec gpath))
         :kind :value
         :path (vec gpath)}
        ::no-extraction))))

(defn- make-dispatch-form
  "Dispatch fn form for a sliced element, one positional component per
   normalized discriminator that has a runtime extraction.

   Returns {:form <(fn [m] ...)> :keep-idx <indices into discriminators>}, or
   nil when no discriminator is extractable at all.

   Discriminators with no extraction (a profile or type whose driver hook is
   unbound or declined, an unresolvable path) are DROPPED rather than
   suppressing the whole group -- but they are dropped from the arm keys too,
   via :keep-idx, so the two sides keep the same arity by construction. A
   dispatch built from a subset is still sound: it only has to route an
   instance to its arm, and the dropped constraint is still enforced inside the
   arm's own schema. dispatch-arm-keys refuses the subset when the projected
   keys stop being distinct, so a weakened dispatch suppresses the :multi
   instead of routing arbitrarily."
  [discriminators base-sch slices]
  (let [n (count discriminators)
        comps (into []
                    (map-indexed (fn [i d] (dispatch-component i n d base-sch slices)))
                    discriminators)
        keep-idx (into [] (remove #(= ::no-extraction (nth comps %))) (range n))
        kept (mapv #(nth comps %) keep-idx)]
    (when (seq kept)
      {:keep-idx keep-idx
       :form (if (= 1 (count kept))
               (let [c (first kept)]
                 (or (:fn-form c)
                     `(~'fn [~'m] ~(:expr c))))
               `(~'fn [~'m] ~(mapv (fn [c]
                                     (or (:expr c)
                                         `(~(:fn-form c) ~'m)))
                                   kept)))})))

(defn- extract-pattern-value
  "Extract a discriminating value from a pattern* or fixed* field on an element.
   Returns [value field-kw] where field-kw is the key within a complex pattern
   (e.g. :system for patternIdentifier), or nil if no pattern found."
  [elem]
  (let [pattern-keys (filter #(or (str/starts-with? (name %) "pattern")
                                  (str/starts-with? (name %) "fixed"))
                             (keys elem))]
    (some (fn [k]
            (let [v (get elem k)]
              (cond
                (string? v) [v nil]
                (map? v) (let [[fk fv] (first (sort-by key v))]
                           [fv (keyword (name fk))])
                :else [v nil])))
          pattern-keys)))

(defn- extract-fixed-value
  "Extract the discriminating scalar value from an element's pattern/fixed fields."
  [elem]
  (first (extract-pattern-value elem)))

(defn- clean-profile-url
  "Strip |version from a FHIR profile canonical."
  [p]
  (when (string? p)
    (let [idx (.indexOf ^String p "|")]
      (if (pos? idx) (.substring ^String p 0 idx) p))))

(defn- extract-profile-url
  "First type.profile canonical on an ElementDefinition, if any.
   Used for slicing discriminators with type=profile."
  [elem]
  (when elem
    (some (fn [t]
            (when-let [ps (:profile t)]
              (some clean-profile-url (if (sequential? ps) ps [ps]))))
          (:type elem))))

(defn- extract-profile-urls
  "ALL type.profile canonicals on an ElementDefinition, cleaned and distinct, in
   declared order. The first element is what extract-profile-url returns, so an
   arm keyed off that stays keyed off that; the rest are the alternatives a
   conformant instance may claim instead, which only a driver hook can
   recognise."
  [elem]
  (when elem
    (not-empty
     (into []
           (comp (mapcat (fn [t]
                           (let [ps (:profile t)]
                             (if (sequential? ps) ps (when ps [ps])))))
                 (keep clean-profile-url)
                 (distinct))
           (:type elem)))))

(defn- extract-type-code
  "First type.code on an ElementDefinition (for type discriminators)."
  [elem]
  (when elem
    (some :code (:type elem))))

(defn- extract-this-discriminator-path
  "For $this discriminators, determine the get-in path from the slice root's pattern.
   e.g. patternIdentifier: {system: ...} => [:system]"
  [elem]
  (when-let [[_ field-kw] (extract-pattern-value elem)]
    (when field-kw [field-kw])))

(defn- clean-path-segment [seg]
  (let [idx (str/index-of seg ":")]
    (if idx (subs seg 0 idx) seg)))

(defn- find-discriminator-match
  "Find the sub-element matching a relative discriminator path under slice-path."
  [sub-elements slice-path disc-path]
  (let [disc-segs (str/split disc-path #"\.")]
    (first
     (filter
      (fn [elem]
        (let [suffix (when (> (count (:path elem)) (count slice-path))
                       (subvec (:path elem) (count slice-path)))
              cleaned (when suffix (mapv clean-path-segment suffix))]
          (= cleaned (vec disc-segs))))
      sub-elements))))

(defn- derive-exists-arm-key
  "Arm key for one exists discriminator against a slice body.
   true/false when derivable, nil when the body does not decide it:
   max=0 at the path => false; min>=1 => true; any constraint strictly below
   the path => true; path (and everything below it) absent => false;
   restated at the path with none of the above => nil.

   Rule order matters: max=\"0\" beats a contradictory deeper constraint, and a
   deeper constraint beats an absent match because a differential may constrain
   a grandchild without restating the level between."
  [sub-elements slice-path disc-path]
  (let [match (find-discriminator-match sub-elements slice-path disc-path)
        disc-segs (vec (str/split disc-path #"\."))
        n (count disc-segs)
        below? (boolean
                (some (fn [elem]
                        (let [suffix (when (> (count (:path elem)) (count slice-path))
                                       (subvec (:path elem) (count slice-path)))
                              cleaned (when suffix (mapv clean-path-segment suffix))]
                          (and cleaned
                               (> (count cleaned) n)
                               (= (subvec cleaned 0 n) disc-segs))))
                      sub-elements))]
    (cond
      (and match (= "0" (str (:max match)))) false
      (and match (some-> (:min match) str parse-long (>= 1))) true
      below? true
      (nil? match) false
      :else nil)))

(defn- discriminator-match-value
  "Value for one discriminator against a matched element.
   profile → type.profile URL; type → type.code; else fixed/pattern.
   exists never reaches here -- it is derived from the slice body's
   cardinality by derive-exists-arm-key."
  [disc-type match]
  (case disc-type
    "profile" (extract-profile-url match)
    "type" (extract-type-code match)
    ;; value and unknown — use fixed/pattern scalars
    (extract-fixed-value match)))

(defn- finalize-dispatch-value
  "Ensure multi arm keys are unique and usable.
   All-nil vectors (failed profile extraction historically) fall back to slice-name."
  [dispatch-value slice-name]
  (cond
    (nil? dispatch-value)
    (keyword slice-name)

    (and (vector? dispatch-value) (every? nil? dispatch-value))
    (keyword slice-name)

    :else dispatch-value))

(defn- extract-dispatch-value
  "Extract the dispatch value for a slice. Returns a map with :dispatch-value and optionally
   :this-path (for $this discriminators, the get-in path to the discriminating field).

   Honors discriminator :type:
   - profile: type.profile on the element at path
   - type: type.code on the element at path
   - exists: true/false derived from the slice body's cardinality
   - value / default: fixed*/pattern* scalars
   - $this path: fixed/pattern on the slice root

   :exists-underivable? marks a slice whose exists arm key the body does not
   decide; the caller must then suppress the :multi entirely, because an arm
   key that does not describe the slice can never be dispatched to.

   :profile-candidates carries the full type.profile list per discriminator
   position for the driver hook, which the arm key alone cannot recover."
  ([discriminators sub-elements slice-path]
   (extract-dispatch-value discriminators sub-elements slice-path nil))
  ([discriminators sub-elements slice-path slice-name]
   (let [results (mapv
                  (fn [{disc-path :path disc-type :type}]
                    (cond
                      (= disc-type "exists")
                      (if (= disc-path "$this")
                        {:value nil :underivable? true}
                        (let [v (derive-exists-arm-key sub-elements slice-path disc-path)]
                          (if (nil? v)
                            {:value nil :underivable? true}
                            {:value v})))

                      (= disc-path "$this")
                      (let [slice-root (first (filter #(= (count (:path %)) (count slice-path))
                                                      sub-elements))]
                        {:value (discriminator-match-value disc-type slice-root)
                         :profiles (when (= disc-type "profile")
                                     (extract-profile-urls slice-root))
                         :this-path (when-not (#{"type" "profile"} disc-type)
                                      (extract-this-discriminator-path slice-root))})

                      :else
                      (let [match (find-discriminator-match sub-elements slice-path disc-path)]
                        {:value (discriminator-match-value disc-type match)
                         :profiles (when (= disc-type "profile")
                                     (extract-profile-urls match))})))
                  discriminators)
         vals (mapv :value results)
         this-path (some :this-path results)
         raw (if (= (count vals) 1) (first vals) vals)]
     {:dispatch-value (finalize-dispatch-value raw slice-name)
      :this-path this-path
      ;; Full arity, aligned index-for-index with `discriminators` (nil outside
      ;; profile positions) so dispatch-component can index it with its own idx.
      ;; Deliberately NOT scalarized at n=1, unlike :dispatch-value.
      :profile-candidates (mapv :profiles results)
      :exists-underivable? (boolean (some :underivable? results))})))

(defn- standalone-dispatch-value
  "When a slice is applied without pending-slicing (profile-on-profile), derive a
   unique multi key from the slice body: prefer a single profile URL, then fixed/
   pattern values, else the slice name."
  [sub-elements slice-path slice-name]
  (let [deeper (filter #(> (count (:path %)) (count slice-path)) sub-elements)
        profiles (into [] (comp (map extract-profile-url) (filter some?) (distinct)) deeper)
        fixeds (into [] (comp (map extract-fixed-value) (filter some?)) deeper)]
    (finalize-dispatch-value
     (cond
       (= 1 (count profiles)) (first profiles)
       (seq profiles) profiles
       (= 1 (count fixeds)) (first fixeds)
       (seq fixeds) fixeds
       :else nil)
     slice-name)))

(defn- type-union-multi?
  "Is this `:multi` a polymorphic slot, or the profile union of a slice-position
   element (`profile-union-patch`), rather than a slicing? Neither dispatches on
   what a slice does, so a slice arm can never be merged into one."
  [sch]
  (let [props (m/properties sch)]
    (boolean (or (:xml/type-union props) (:fhir/profile-union props)))))

(defn- as-sequential-multi
  "If sch is a SLICE :multi or [:sequential slice-multi], return
   [sequential? multi-sch], else nil. A polymorphic slot is also a :multi but
   its arms are keyed by datatype name, so merging a profile slice into it
   would add an arm nothing can ever dispatch to."
  [sch]
  (when sch
    (let [sch (or (counted-sequential sch) sch)
          t (try (m/type sch) (catch Exception _ nil))]
      (cond
        (= t :multi) (when-not (type-union-multi? sch) [false sch])
        (= t :sequential)
        (let [inner (first (m/children sch))
              it (when inner (try (m/type inner) (catch Exception _ nil)))]
          (when (and (= it :multi) (not (type-union-multi? inner)))
            [true inner]))
        :else nil))))

(defn- find-and-remove-base-form
  [form-vec base-k]
  (let [idx (some (fn [[i f]]
                    (when (and (seq? f)
                               (= 'mu/update (first f))
                               (= base-k (second f)))
                      i))
                  (map-indexed vector form-vec))]
    (if idx
      [(into (subvec form-vec 0 idx) (subvec form-vec (inc idx)))
       (nth form-vec idx)]
      [form-vec nil])))

(defn- extract-inner-element-form
  "Returns [inner-form sequential?] where sequential? indicates whether the
   base form was wrapped in [:sequential ...]."
  [base-form]
  (when base-form
    (let [inner-fn (when (and (seq? base-form) (= 'mu/update (first base-form)))
                     (nth base-form 2 nil))
          body (when (and (seq? inner-fn) (= 'fn (first inner-fn)))
                 (last inner-fn))]
      (if (and (vector? body) (= :sequential (first body)))
        [(second body) true]
        [body false]))))

(defn- project-dispatch-value
  "Project a stored arm key onto the discriminators make-dispatch-form kept.
   Returns nil when the key cannot be projected -- it was never a full-arity
   vector (extraction failed outright and finalize-dispatch-value substituted
   the slice name), or a kept position carries no value. Either way no
   computable dispatch could reach this arm, so the caller suppresses."
  [dispatch-value n keep-idx]
  (when (and (vector? dispatch-value) (= n (count dispatch-value)))
    (let [projected (mapv #(nth dispatch-value %) keep-idx)]
      (when (not-any? nil? projected)
        (if (= 1 (count projected)) (first projected) projected)))))

(defn- dispatch-arm-keys
  "Final :multi arm keys, one per slice in order, or nil to suppress the group.

   When every discriminator was kept this is the historical expression
   verbatim, so the 1489 value-discriminated groups emit byte-identical keys.

   A group is held to a stricter bar when it is exists-discriminated or when
   the dispatch dropped a discriminator: every key must be fully derived and
   distinct from the others. Collided keys must lose the :multi here, before
   the last-wins dedupe in flush-pending-slicing silently keeps one arbitrary
   arm and drops the rest."
  [discriminators slices keep-idx]
  (let [n (count discriminators)
        full? (= n (count keep-idx))
        exists-group? (boolean (some #(= "exists" (:type %)) discriminators))
        ks (if full?
             (mapv (fn [{:keys [dispatch-value slice-name]}]
                     (finalize-dispatch-value dispatch-value slice-name))
                   slices)
             (mapv (fn [{:keys [dispatch-value]}]
                     (project-dispatch-value dispatch-value n keep-idx))
                   slices))]
    (when (and (not-any? nil? ks)
               (or (not (or exists-group? (not full?)))
                   (and (not-any? :exists-underivable? slices)
                        (apply distinct? ks))))
      ks)))

(defn- report-uncompiled-slice!
  [element-id slice-name reason]
  (when *uncompiled-slices*
    (swap! *uncompiled-slices* conj {:definition (or *current-definition* (:url *referencing-definition*))
                                     :element element-id
                                     :slice slice-name
                                     :reason reason})))

(defn- wildcard-exists? [{:keys [type path]}]
  (and (= "exists" type) (= "*" path)))

(defn- expand-wildcard-exists
  "Replace an `exists` discriminator on path `*` with one `exists` per direct
  child that some slice requires, then re-derive every slice's arm key.

  `*` is not FHIRPath. C-CDA R2.1 uses it (ProblemSection,
  AdvanceDirectivesSection Section.entry) for \"the slice is the entry whose
  act / observation / organizer is present\", which FHIR cannot state as one
  discriminator; HL7 later rewrote both as per-child discriminators. Read
  literally, every slice keys it the same and the group loses its :multi.

  A child every slice requires distinguishes none of them and is left out, so
  an instance missing it still reaches its arm and fails there. The expansion
  needs every slice, so it runs at flush rather than when the slicing is
  first seen."
  [{:keys [discriminators slices] :as group}]
  (if-not (some wildcard-exists? discriminators)
    group
    (let [required (fn [{:keys [sub-elements slice-path]}]
                     (into []
                           (comp (filter #(= (inc (count slice-path)) (count (:path %))))
                                 (map #(clean-path-segment (peek (:path %))))
                                 (filter #(true? (derive-exists-arm-key sub-elements slice-path %)))
                                 (distinct))
                           sub-elements))
          per-slice (mapv required slices)
          children (into []
                         (comp cat
                               (distinct)
                               (remove (fn [c] (every? #(some #{c} %) per-slice))))
                         per-slice)
          expanded (normalize-discriminators
                    (into []
                          (mapcat #(if (wildcard-exists? %)
                                     (map (fn [c] {:type "exists" :path c}) children)
                                     [%]))
                          discriminators))]
      (assoc group
             :discriminators expanded
             :slices (mapv (fn [{:keys [sub-elements slice-path slice-name] :as slice}]
                             (merge slice
                                    (select-keys (extract-dispatch-value expanded sub-elements slice-path slice-name)
                                                 [:dispatch-value :this-path :exists-underivable? :profile-candidates])))
                           slices)))))

(declare flush-inherited-group)

(defn- slice-cardinality
  "The {:min :max} of a slice's own element, for the slicing record and the
   counts. The snapshot answers first, as it does for `*element-min*`'s other
   readers: a differential restates a bound only where the profile changes it,
   and a tool that relaxes a bound edits the snapshot too. The differential is
   the fallback for a definition shipped without one. Nil entries mean neither
   states it."
  [{:keys [sub-elements slice-path]}]
  (let [e (some #(when (= (:path %) slice-path) %) sub-elements)]
    {:min (or (get *element-min* slice-path) (some-> (:min e) str parse-long))
     :max (or (get *element-max* slice-path) (some-> (:max e) str))}))

(defn- slicing-record
  "The record a later derivation reads to rebuild this group's :multi; see
   doc/inherited-slices-and-slice-counts.md 3.1. `slices` and `arm-keys` are
   parallel. A slice is :collided? when a later slice shares its key, because
   the last-wins dedupe then keeps only the later arm."
  [{:keys [discriminators rules field-is-sequential? base-sch] :as group}
   raw-discriminators keep-idx slices arm-keys]
  (let [ks (vec arm-keys)]
    {:discriminators discriminators
     :raw-discriminators raw-discriminators
     :keep-idx keep-idx
     :rules rules
     :field-is-sequential? field-is-sequential?
     :multi? true
     :element-sch base-sch
     :default? (not= rules "closed")
     :arms (into []
                 (map-indexed
                  (fn [i {:keys [slice-name dispatch-value profile-candidates exists-underivable?] :as slice}]
                    (merge {:slice-name slice-name
                            :this-path (:this-path slice)
                            :dispatch-value dispatch-value
                            :profile-candidates profile-candidates
                            :exists-underivable? (boolean exists-underivable?)
                            :key (ks i)
                            :routable? (not (keyword? (ks i)))
                            :collided? (boolean (some #(= (ks i) %) (subvec ks (inc i))))}
                           (slice-cardinality slice))))
                 slices)}))

(defn- record-slicing!
  [element-id record]
  (when (and *slicings* element-id)
    (swap! *slicings* assoc element-id record)))

(defn- counted-arms
  "The arms of a slicing record that compile to a count, in arm order: a slice
   with `min` above 0 or a numeric `max` (\"0\" included). Each wanted slice the
   dispatch cannot count is reported to `*uncompiled-slices*` with its reason
   instead, when `report?` accepts it, because counting it would reject
   instances the :multi routes correctly:

   - the field does not repeat (the type slices of a single value);
   - the slice's key is one the dispatch can never return, because
     `finalize-dispatch-value` substituted the slice-name keyword (a slice that
     states no value at a kept discriminator path). Its arm is dead today and a
     count would turn that into a false rejection for every instance;

   Two slices sharing a key (the last-wins dedupe keeps one arm) are both
   counted: a count is over the occurrences that match the slice, not over the
   arm the dispatch picks.

   Occurrences that reach the default arm belong to no slice and count for
   none: in an open slicing they are allowed, and a closed slicing has no
   default arm, so its :multi already rejects them."
  [{:keys [arms multi? field-is-sequential?]} element-id report?]
  (let [wanted? (fn [{mn :min mx :max}]
                  (or (some-> mn pos?) (boolean (and mx (not= "*" mx)))))
        ]
    (into []
          (keep (fn [{:keys [slice-name key routable?] :as arm}]
                  (when (wanted? arm)
                    (let [reason (cond
                                   (not multi?) :count-no-multi
                                   (not field-is-sequential?) :count-non-repeating
                                   (not routable?) :count-unroutable-key)]
                      (if reason
                        (do (when (report? slice-name)
                              (report-uncompiled-slice! element-id slice-name reason))
                            nil)
                        arm)))))
          arms)))

(defn- numeric-max
  "The upper bound of a slice as a number, nil for the FHIR \"*\" or no bound."
  [mx]
  (when (and mx (not= "*" mx)) (parse-long mx)))

(defn- make-matcher-form
  "Form evaluating to (fn [m] #{slice-name ...}): the slices of `arms` the
   occurrence `m` matches, which is what FHIR counts. A slice matches when every
   kept discriminator agrees with the slice's component of its arm key; a nil
   component states nothing and agrees with any occurrence.

   - value, pattern, $this: some value of the occurrence at the discriminator's
     path equals the slice's (every element of a repeating step is looked at,
     where the dispatch reads the first);
   - exists: the child's presence equals the slice's;
   - profile, type: the occurrence claims the slice's profile through
     `*discriminator-claims-fn*`, else its dispatch value equals the slice's.

   `arms` is every arm of the slicing, which the hooks need whole; `counted`
   the arms the matcher answers for. Nil when a kept discriminator can no longer
   be evaluated. Unlike the
   dispatch this is not a routing decision, so an occurrence may match several
   slices. See doc/inherited-slices-and-slice-counts.md, Round 2."
  [element-id discriminators base-sch arms counted keep-idx]
  (let [n (count discriminators)
        comps (mapv #(dispatch-component % n (nth discriminators %) base-sch arms) keep-idx)
        soft? (if-let [f *count-soft-discriminator-fn*]
                (into #{}
                      (keep-indexed
                       (fn [j i]
                         (let [{:keys [type path]} (nth discriminators i)]
                           (when (and (not= "$this" path)
                                      (#{"value" "pattern"} type)
                                      (f {:element-id element-id :path path :type type}))
                             j))))
                      keep-idx)
                #{})]
    (when (not-any? #(= ::no-extraction %) comps)
      (let [slot-expr (fn [{:keys [kind path expr fn-form claims-form]}]
                        (case kind
                          :value `(~'into #{} (~'remove ~'nil?) (~'at ~'m ~path))
                          :exists `(~'boolean (~'seq (~'remove ~'nil? (~'at ~'m ~path))))
                          :hook (if claims-form `(~claims-form ~'m) `(~fn-form ~'m))))
            set-slot? (fn [{:keys [kind claims-form]}] (or (= kind :value) (and (= kind :hook) claims-form)))
            component (fn [dv i]
                        (if (= n 1)
                          dv
                          (when (and (vector? dv) (= n (count dv))) (nth dv i))))
            clauses (fn [hard-only? {:keys [dispatch-value]}]
                      (into []
                            (keep-indexed
                             (fn [j c]
                               (when-let [cv (and (not (and hard-only? (soft? j)))
                                                  (component dispatch-value (nth keep-idx j)))]
                                 (if (set-slot? c)
                                   `(~'contains? (~'nth ~'vs ~j) ~cv)
                                   `(= ~cv (~'nth ~'vs ~j))))))
                            comps))
            drift-arm? (fn [arm]
                         (and (seq soft?)
                              (some (fn [j] (component (:dispatch-value arm) (nth keep-idx j))) soft?)
                              (seq (clauses true arm))))]
        (with-meta
        `(~'fn [~'m]
          (~'let [~'at (~'fn ~'at [~'x ~'path]
                        (~'if (~'empty? ~'path)
                         [~'x]
                         (~'let [~'p (~'first ~'path)]
                          (~'cond
                           (~'integer? ~'p) (~'if (~'sequential? ~'x)
                                             (~'mapcat (~'fn [~'e] (~'at ~'e (~'rest ~'path))) ~'x)
                                             (~'at ~'x (~'rest ~'path)))
                           (~'map? ~'x) (~'at (~'get ~'x ~'p) (~'rest ~'path))
                           :else nil))))
                  ~'vs [~@(map slot-expr comps)]]
           (~'cond-> #{}
            ~@(mapcat (fn [{:keys [slice-name] :as arm}]
                        (let [cs (clauses false arm)]
                          (cond-> [(if (seq cs) `(~'and ~@cs) true)
                                   `(~'conj ~slice-name)]
                            (drift-arm? arm)
                            (into [`(~'and ~@(clauses true arm))
                                   `(~'conj [:drift ~slice-name])]))))
                      counted))))
        {:drift? (boolean (some drift-arm? counted))})))))

(defn- slice-count-fn-form
  [drift? {:keys [slice-name min max]}]
  (let [exact `(~'count (~'filter (~'fn [~'x] (~'contains? (~'matcher ~'x) ~slice-name)) ~'xs))
        n (if drift?
            `(~'let [~'exact ~exact]
              (~'if (~'pos? ~'exact)
               ~'exact
               (~'min 1 (~'count (~'filter (~'fn [~'x] (~'contains? (~'matcher ~'x) [:drift ~slice-name])) ~'xs)))))
            exact)]
    `(~'fn [~'xs]
      (~'or (~'not (~'sequential? ~'xs))
       ~(if-let [mx (numeric-max max)]
          `(~'<= ~(or min 0) ~n ~mx)
          `(~'<= ~(or min 0) ~n))))))

(defn- counted-form
  "Wrap `sequential-form`, a [:sequential [:multi {:dispatch dispatch} ...]],
   into the counted :and of doc/inherited-slices-and-slice-counts.md 5.1, with
   the dispatch bound once as `dispatch` for the multi and every count. One :fn
   per slice so `m/explain` reports each failing slice on its own; the :fn
   properties name the slice and the sliced element's id, which is what a
   consumer attributing a count error (it arrives at the field's value path,
   with no slice segment) can look up."
  [dispatch-expr sequential-form counted element-id matcher-expr]
  `(~'let [~'dispatch ~dispatch-expr
           ~'matcher ~matcher-expr]
    [:and {:fhir/slice-counts ~(mapv (fn [{:keys [key slice-name min max]}]
                                       [key slice-name (or min 0) (numeric-max max)])
                                     counted)}
     ~sequential-form
     ~@(map (fn [{:keys [slice-name min max] :as arm}]
              `[:fn {:fhir/slice-name ~slice-name
                     :fhir/slice-id ~(str element-id ":" slice-name)
                     :min ~(or min 0)
                     :max ~(numeric-max max)
                     :error/message ~(str "slice " slice-name ": expected "
                                          (or min 0) ".." (or max "*") " occurrences")}
                ~(slice-count-fn-form (:drift? (meta matcher-expr)) arm)])
            counted)]))

(defn- requires-field?
  [element-id counted]
  (boolean (and (some #(some-> (:min %) pos?) counted)
                (not (when-let [f *slice-minimum-optional-field-fn*]
                       (f {:element-id element-id}))))))

(defn- flush-own-slicings
  [acc]
  (if-let [pending (:pending-slicing acc)]
    (reduce-kv
     (fn [acc base-k group]
      (let [{:keys [discriminators rules base-form base-sch field-is-sequential? slices] :as expanded}
            (expand-wildcard-exists group)]
       (if (empty? slices)
         acc
         ;; The dispatch fn and the arm keys are built from one shared list of
         ;; kept discriminators, so they agree by construction; arm-keys is nil
         ;; when that agreement cannot be reached and the :multi is dropped.
         (let [{dispatch-form :form keep-idx :keep-idx}
               (make-dispatch-form discriminators base-sch slices)
               arm-keys (when dispatch-form
                          (dispatch-arm-keys discriminators slices keep-idx))
               dispatch-form (when arm-keys dispatch-form)]
          (if (nil? dispatch-form)
           ;; No valid discriminator paths — skip :multi wrapping, just use base-form
           (do
             (when *compile-slice-counts*
               (counted-arms {:arms (mapv (fn [slice]
                                            (assoc (slice-cardinality slice) :slice-name (:slice-name slice)))
                                          slices)
                              :multi? false}
                             (:element-id group) any?))
             (record-slicing! (:element-id group)
                              {:discriminators discriminators
                               :raw-discriminators (:discriminators group)
                               :rules rules
                               :field-is-sequential? field-is-sequential?
                               :multi? false
                               :element-sch base-sch
                               :arms []})
             (if base-form
               (update acc :form conj base-form)
               acc))
           (let [[raw-base-form _form-sequential?] (extract-inner-element-form base-form)
               ;; Use field-is-sequential? (known at generation time) to emit the
               ;; correct unwrap form directly, avoiding a runtime type check.
               unwrap-form `(~'-> (~'mu/get ~'sch 0) (~'m/schema ~'options) ~'m/deref)
               inner-elem (if field-is-sequential? unwrap-form 'sch)
               fix-base (fn [f]
                          (cond
                            (nil? f) inner-elem
                            (= 'sch f) inner-elem
                            (and (seq? f) (= '-> (first f)) (= 'sch (second f)))
                            (let [steps (drop 2 f)
                                  steps (if (and (seq steps) (= 'm/deref (first steps)))
                                          (rest steps) steps)]
                              `(~'-> (~'mu/get ~'sch 0) (~'m/schema ~'options) ~'m/deref ~@steps))
                            ;; (-> SomeType/sch (m/schema options) m/deref ...) — replace base with inner-elem
                            (and (seq? f) (= '-> (first f)) (symbol? (second f))
                                 (some-> (second f) str (.contains "/")))
                            (let [steps (drop 2 f)
                                  ;; Skip (m/schema options) and any m/deref — inner-elem already has them
                                  steps (if (and (seq steps) (seq? (first steps)) (= 'm/schema (ffirst steps)))
                                          (rest steps) steps)
                                  steps (if (and (seq steps) (= 'm/deref (first steps)))
                                          (rest steps) steps)]
                              (if (seq steps)
                                `(~'-> ~@(rest unwrap-form) ~@steps)
                                inner-elem))
                            (and (seq? f) (= 'mu/update (first f))
                                 (or (and (= 'sch (second f)) (= 0 (nth f 2 nil)))
                                     (= 0 (second f))))
                            inner-elem
                            ;; (mu/get sch 0) — max=1 unwrap, redundant inside :multi
                            (and (seq? f) (= 'mu/get (first f))
                                 (or (and (= 'sch (second f)) (= 0 (nth f 2 nil)))
                                     (= 0 (second f))))
                            inner-elem
                            :else f))
               base-element-form (fix-base raw-base-form)
               entries (mapv
                        (fn [dv {:keys [form]}]
                          (let [unwrap-mu-update-0 (fn [f]
                                                     (when (and (seq? f) (= 'mu/update (first f)))
                                                       (cond
                                                         (and (= 'sch (second f)) (= 0 (nth f 2 nil)))
                                                         (let [inner-fn (nth f 3 nil)]
                                                           (when (and (seq? inner-fn) (= 'fn (first inner-fn)))
                                                             (last inner-fn)))
                                                         (= 0 (second f))
                                                         (let [inner-fn (nth f 2 nil)]
                                                           (when (and (seq? inner-fn) (= 'fn (first inner-fn)))
                                                             (last inner-fn))))))
                                fix-sch-ref (fn [f]
                                              (cond
                                                (and (seq? f) (= '-> (first f)) (= 'sch (second f)))
                                                (let [steps (drop 2 f)
                                                      steps (if (and (seq steps) (= 'm/deref (first steps)))
                                                              (rest steps) steps)]
                                                  `(~'-> (~'mu/get ~'sch 0) (~'m/schema ~'options) ~'m/deref ~@steps))
                                                ;; (-> Type/sch (m/schema options) m/deref ...) → replace with inner-elem + steps
                                                (and (seq? f) (= '-> (first f)) (symbol? (second f))
                                                     (some-> (second f) str (.contains "/")))
                                                (let [steps (drop 2 f)
                                                      steps (if (and (seq steps) (seq? (first steps)) (= 'm/schema (ffirst steps)))
                                                              (drop 2 steps) steps)]
                                                  (if (seq steps)
                                                    `(~'-> ~@(rest unwrap-form) ~@steps)
                                                    inner-elem))
                                                (and (seq? f) (= '-> (first f)) (seq? (second f)))
                                                (if-let [body (unwrap-mu-update-0 (second f))]
                                                  `(~'-> ~body ~@(drop 2 f))
                                                  f)
                                                (unwrap-mu-update-0 f) nil
                                                ;; (mu/get sch 0) — max=1 unwrap, drop inside :multi
                                                (and (seq? f) (= 'mu/get (first f))) nil
                                                :else f))
                                fixed-forms (into [] (keep fix-sch-ref) form)
                                constrained
                                (cond
                                  (and (= (count fixed-forms) 1) (seq? (first fixed-forms)) (= '-> (first (first fixed-forms))))
                                  (first fixed-forms)
                                  ;; A single non-seq form (e.g. [:ref kw]) replaces the schema directly —
                                  ;; threading it with -> would call the vector as a function, producing nil.
                                  (and (= (count fixed-forms) 1) (not (seq? (first fixed-forms))))
                                  (first fixed-forms)
                                  (seq fixed-forms)
                                  (if (and (seq? base-element-form) (= '-> (first base-element-form)))
                                    `(~'-> ~@(rest base-element-form) ~@fixed-forms)
                                    `(~'-> ~base-element-form ~@fixed-forms))
                                  :else base-element-form)]
                            [dv constrained]))
                        arm-keys
                        slices)
               ;; A source profile can carry pairwise-identical slices whose
               ;; finalized dispatch values collide (RiskConcernAct declares
               ;; the same REFR entryRelationship twice under two slice
               ;; names); duplicate :multi keys fail schema compilation.
               ;; Keep the last arm per dispatch value, at the position of
               ;; its first occurrence.
               entries (reduce (fn [out [dv _ :as entry]]
                                 (let [idx (first (keep-indexed
                                                   (fn [i [dv2 _]] (when (= dv dv2) i))
                                                   out))]
                                   (if idx (assoc out idx entry) (conj out entry))))
                               []
                               entries)
               default-entry (when (not= rules "closed")
                               [:malli.core/default base-element-form])
               all-entries (cond-> entries default-entry (conj default-entry))
               record (slicing-record expanded (:discriminators group) keep-idx slices arm-keys)
               counted (when *compile-slice-counts*
                         (counted-arms record (:element-id group) any?))
               matcher (when (seq counted)
                         (make-matcher-form (:element-id group) discriminators base-sch (:arms record) counted keep-idx))
               counted (if (or matcher (empty? counted))
                         counted
                         (do (doseq [{:keys [slice-name]} counted]
                               (report-uncompiled-slice! (:element-id group) slice-name :count-no-matcher))
                             []))
               multi-form (if (seq counted)
                            (counted-form dispatch-form
                                          `[:sequential
                                            [:multi {:dispatch ~'dispatch}
                                             ~@all-entries]]
                                          counted
                                          (:element-id group)
                                          matcher)
                            `[:sequential
                              [:multi {:dispatch ~dispatch-form}
                               ~@all-entries]])
               update-form `(~'mu/update ~base-k (~'fn [~'sch] ~multi-form))
               required? (requires-field? (:element-id group) counted)]
           (record-slicing! (:element-id group)
                            (assoc record :counted? (boolean (seq counted)) :required? required?))
           (cond-> (update acc :form conj update-form)
             required? (update :form conj
                               `(~'mu/update-entry-properties ~base-k ~'merge {:optional false})))))))))
     (dissoc acc :pending-slicing)
     pending)
    acc))

(defn- flush-pending-slicing
  "Emit every group pending on this level: groups rebuilt from an inherited
   record (`flush-inherited-group`) and groups this definition declared itself."
  [acc]
  (if-let [pending (:pending-slicing acc)]
    (let [acc (reduce-kv (fn [acc k group]
                           (if (:inherited? group) (flush-inherited-group acc k group) acc))
                         acc
                         pending)]
      (flush-own-slicings (update acc :pending-slicing
                                  #(into {} (remove (comp :inherited? val)) %))))
    acc))

;; ---------------------------------------------------------------------------
;; compute-element-patch
;; ---------------------------------------------------------------------------

(defn- patch-with-sub-elements
  "Shared transduction for :map/:or and :ref/:lazy-ref patches.
   Flushes at completion so slicing discovered below this level is emitted here:
   callers only read :sch and :form off the returned acc, so an unflushed
   :pending-slicing would be discarded along with the slice arms it holds."
  [acc sub-elements main-path]
  (transduce
   (map identity)
   (fn ([acc] (flush-pending-slicing acc))
     ([acc [_k items]]
      (element-definition->attribute acc main-path items)))
   acc
   (group-sub-elements main-path sub-elements)))

(defn- prepend-base-sym
  "Prepend a base schema symbol to the form vector, threading into any existing -> form."
  [f base-sym]
  (if (and (seq f) (seq? (first f)) (= '-> (first (first f))))
    [`(~'-> ~base-sym ~@(rest (first f)))]
    (if (empty? f)
      [`(~'-> ~base-sym (~'m/schema ~'options) ~'m/deref)]
      [`(~'-> ~base-sym (~'m/schema ~'options) ~'m/deref ~@f)])))

(defn- splice-resource-type-form
  "Splice a mu/update-properties call into a form vector to set :resourceType,
   and the snapshot element order when one is known for this path."
  [f rt]
  (let [order   (get *element-order* rt)
        rt-form `(~'mu/update-properties
                  (~'fn [~'props]
                        (~'-> (~'or ~'props {:closed true})
                              (~'assoc :resourceType ~rt)
                              ~@(when (seq order)
                                  [`(~'assoc :fhir/element-order ~order)]))))]
    (if (seq f)
      (let [[tf ty opts & tail] (first f)]
        (if (= tf '->)
          [`(~tf ~ty ~opts ~rt-form ~@tail)]
          (conj (vec f) rt-form)))
      [rt-form])))

(defn- patch-element [acc _id attr-type _main-attr sub-elements main-path]
  (let [old-sch (:sch acc)
        raw-code (:code attr-type)
        add-rt? (not= (count main-path) 1)
        rt (when add-rt? (str/join "." main-path))
        base-primitive (when raw-code (fhir-primitives raw-code))
        base-kw (when-not base-primitive
                  (cond
                    raw-code          (lookup-schema-kw raw-code)
                    *canonical-index* (lookup-schema-kw "Element")
                    :else             (keyword (str base-ns-prefix ".Element")
                                               (str "v" (str/replace (:version *referencing-definition*) "." "-")))))]
    (when (and (not base-primitive) (not old-sch) (nil? (resolve-malli-sch base-kw)))
      (println "NO BASE-SCH FOUND FOR:" base-kw "raw-code:" raw-code))
    (let [field-info (:field-info acc)
          ;; Use shape ref-kw for resolution when available, fall back to malli
          resolved-old-sch (if-let [ref-kw (:ref-kw field-info)]
                             (resolve-ref-kw ref-kw)
                             (let [resolved (resolve-sch-through-refs old-sch)]
                               (if (and (vector? resolved) (= :lazy-ref (first resolved)))
                                 (:form (get @*local-registry* (second resolved)))
                                 resolved)))
          ;; Use shape for map check when available, fall back to malli
          old-sch-map? (if field-info
                         (or (shape/complex? field-info) (shape/ref? field-info))
                         (and resolved-old-sch
                              (try (= :map (m/type (if (vector? resolved-old-sch)
                                                     resolved-old-sch
                                                     (m/schema resolved-old-sch external-registry))))
                                   (catch Exception _ false))))
          ;; The type the emitted form threads from at runtime. Prefer the ref
          ;; of the actual inherited schema: on a multi-typed field (the CDA ANY
          ;; choice) the compiled entry holds the LAST declared variant, while
          ;; the shape's :ref-kw recorded the FIRST, so the shape record is
          ;; stale exactly where this decision matters.
          inherited-kw (or (ref-kw-from-sch old-sch) (:ref-kw field-info))
          ;; A polymorphic slot holds a choice, not a ref: there is no single
          ;; inherited type to compare against, and the shape's :ref-kw names
          ;; only the default arm. A differential that declares one concrete type
          ;; there is narrowing the choice, so it is always an override --
          ;; threading onto the choice would patch a schema that has no entries.
          multi-typed-inherited? (or (shape/multi-typed? field-info)
                                     (= :multi (try (m/type old-sch)
                                                    (catch Exception _ nil))))
          ;; When the differential declares a type that differs from the inherited
          ;; one, the declared type is authoritative: descend into it and emit a
          ;; base-fn thread instead of updating the inherited field schema.
          ;; Namespaces are compared instead of full keywords because the CDA
          ;; driver registers the same type under several version keywords
          ;; (aliases) that differ only in the keyword name; the namespace keeps
          ;; the package path + type name and drops only the version segment.
          declared-override? (and raw-code
                                  (not base-primitive)
                                  (not (#{"Element" "BackboneElement"} raw-code))
                                  base-kw
                                  (some? (resolve-malli-sch base-kw))
                                  (or multi-typed-inherited?
                                      (and (keyword? inherited-kw)
                                           (not= (namespace base-kw)
                                                 (namespace inherited-kw)))))
          effective-old-sch (if (or declared-override?
                                    (and resolved-old-sch (not old-sch-map?)))
                              nil
                              resolved-old-sch)]
      (transduce
       (map identity)
       (fn ([acc]
            (let [acc (flush-pending-slicing acc)
                  acc-val (if-not effective-old-sch
                            (if base-primitive
                              acc
                              (do
                                (swap! *references-atom* conj base-kw)
                                ;; :type-override? tells the caller the emitted
                                ;; base thread is authoritative and must not be
                                ;; re-threaded from the inherited field schema.
                                (cond-> (update acc :form #(prepend-base-sym % (kw->base-fn-form base-kw)))
                                  declared-override? (assoc :type-override? true))))
                            acc)]
              (if add-rt?
                (-> acc-val
                    (update :form splice-resource-type-form rt))
                acc)))
         ([acc [_k items]]
          (element-definition->attribute acc main-path items)))
       (assoc acc :sch (cond
                         effective-old-sch
                         (cond-> effective-old-sch
                           add-rt? (mu/assoc :resourceType [:enum rt]))

                         base-primitive
                         (m/schema base-primitive external-registry)

                         :else
                         (cond-> (resolve-malli-sch base-kw)
                           add-rt? (mu/assoc :resourceType [:enum rt]))))
       (group-sub-elements main-path sub-elements)))))

(defn- dispatch-from-field-info
  "Derive compute-element-patch dispatch value from shape field-info when FHIR type code is nil."
  [field-info old-sch]
  (cond
    ;; The shape only describes the StructureDefinition's own root fields, so
    ;; anything more than one level down has no field-info. Introspect the
    ;; schema we are standing on instead — returning nil here drops every
    ;; sub-element below that level, which is how nested slicing went missing.
    (nil? field-info)
    (let [t (some-> old-sch m/type)]
      (cond
        (#{:map :or} t) t
        ;; Only follow refs that name another generated schema. A
        ;; contentReference ref carries a local-registry string ("#Foo.bar")
        ;; that resolve-malli-sch cannot resolve, and descending into it emits
        ;; mu/assoc against the ref itself.
        (and (#{:ref :lazy-ref} t)
             (keyword? (first (m/children old-sch))))
        t))

    (shape/complex? field-info) :map
    (shape/ref? field-info) :ref
    ;; Fall back to malli introspection for edge cases (:or, :vector, etc.)
    old-sch (some-> old-sch m/type)
    :else nil))

(defn- slice-position?
  "Is the element at `path` a slice, or a child hanging directly off a slice
   arm? Both are reached only through a slicing's dispatch."
  [path]
  (boolean (some #(and (string? %) (str/includes? % ":")) (take-last 2 path))))

(defn- profile-union-patch
  "The value schema form of a slice-position element whose type lists several
   profiles, or nil when the element is not one or the union cannot be built.

   type.profile is any-of, so the element is a union of the profile schemas:
   a :multi dispatched by the driver's profile hook (called as for a $this
   profile discriminator, one arm per profile) when the hook can tell the
   profiles apart, whose default arm is the :or of them, else the :or alone.
   The :multi carries `:fhir/profile-union` so no walk mistakes it for a slicing.

   Only under `*rebuild-inherited-slicings*` and `*honor-child-type-profile*`.
   Without them, or when the union cannot be built, the element keeps the
   declared base type, as before. A degradation that matters is reported to
   `*uncompiled-slices*`: a profile no package defines (the union would be
   narrower than any-of), or constraints below the element (the union has no
   children to patch)."
  [{:keys [code profile]} sub-elements main-path]
  (when (and *rebuild-inherited-slicings*
             *honor-child-type-profile*
             (> (count profile) 1)
             (slice-position? main-path)
             code
             (not (fhir-primitives code))
             (not= "Resource" code)
             (not (str/starts-with? code "http://hl7.org/fhirpath/System.")))
    (let [canonicals (into [] (comp (keep clean-profile-url) (distinct)) profile)
          kws (mapv profile-canonical-kw canonicals)
          element-id (str/join "." main-path)
          slice-name (some #(when (and (string? %) (str/includes? % ":"))
                              (subs % (inc (str/index-of % ":"))))
                           (reverse main-path))]
      (cond
        (some nil? kws)
        (do (doseq [[c kw] (map vector canonicals kws) :when (nil? kw)]
              (when *unresolved-profiles*
                (swap! *unresolved-profiles* conj
                       {:profile c :from *current-definition* :degraded-to (lookup-schema-kw code)})))
            (report-uncompiled-slice! element-id slice-name :multi-profile-unresolved)
            nil)

        (some #(> (count (:path %)) (count main-path)) sub-elements)
        (do (report-uncompiled-slice! element-id slice-name :multi-profile-with-constraints)
            nil)

        :else
        (do (doseq [kw kws] (swap! *references-atom* conj kw))
            (let [refs (mapv (fn [kw] `[:ref ~kw]) (distinct kws))
                  or-form (if (= 1 (count refs)) (first refs) `[:or ~@refs])
                  dispatch (when (and (> (count canonicals) 1) (> (count refs) 1))
                             (when-let [hook *discriminator-dispatch-fn*]
                               (hook {:type "profile"
                                      :path nil
                                      :discriminator {:type "profile" :path "$this"}
                                      :arms (mapv (fn [c] {:dispatch-value c :slice-name c :profiles [c]})
                                                  canonicals)
                                      :base-sch nil})))]
              (if dispatch
                `[:multi {:dispatch ~dispatch :fhir/profile-union true}
                  ~@(map (fn [c kw] `[~c [:ref ~kw]]) canonicals kws)
                  [:malli.core/default ~or-form]]
                or-form)))))))

(defn compute-element-patch
  [{old-sch :sch :as acc} id {:keys [code] :as attr-type} main-attr sub-elements main-path]
  (if-let [union (type-union-form attr-type)]
    ;; A polymorphic slot's value schema is the choice itself. :sch is nil so the
    ;; caller reads no single ref off it; the shape records the default arm's
    ;; keyword explicitly instead. Intercepting here rather than in prim-or-ref
    ;; keeps it upstream of the has-deeper-sub? split, so it stays correct if a
    ;; package ever constrains a sub-element under such a slot.
    (assoc acc :sch nil :form [union])
    (if-let [profile-union (profile-union-patch attr-type sub-elements main-path)]
      (assoc acc :sch nil :form [profile-union])
    (let [field-info (:field-info acc)
          dispatch (if code
                     code
                     (dispatch-from-field-info field-info old-sch))]
      (case dispatch
        (:map :or)
        (patch-with-sub-elements (update acc :sch unwrap-sequential) sub-elements main-path)

        (:ref :lazy-ref)
        (let [ref-target (or (:ref-kw field-info)
                             (some-> old-sch m/children first))]
          (patch-with-sub-elements
           (assoc acc :sch (resolve-malli-sch ref-target))
           sub-elements main-path))

        nil
        (if-some [contentReference (:contentReference main-attr)]
          (let [cr (if-let [idx (str/index-of contentReference "#")]
                     (subs contentReference idx)
                     contentReference)]
            (assoc acc :sch [:lazy-ref cr] :form [[:ref cr]]))
          acc)

        (:string :boolean :enum) acc

        ("Element" "BackboneElement")
        (patch-element acc id attr-type main-attr sub-elements main-path)

        :vector
        (let [inner-sch (second (:sch acc))
              inner-acc (assoc acc :sch inner-sch)
              patched-acc (compute-element-patch inner-acc id attr-type main-attr sub-elements main-path)]
          (assoc patched-acc :sch [:vector (:sch patched-acc)]))

        ;; default
        (let [has-deeper-sub? (some #(> (count (:path %)) (count main-path)) sub-elements)
              is-primitive? (boolean (when code (fhir-primitives code)))]
          (if (and has-deeper-sub? (not is-primitive?))
            (patch-element acc id attr-type main-attr sub-elements main-path)
            ;; The snapshot answers first: it already folds this SD's own
            ;; differential in, and the differential restates `min` only where
            ;; the profile changes it, so the element in hand is silent at 304
            ;; of the 865 narrowing sites -- including every defective one. The
            ;; differential min is the fallback for a definition shipped
            ;; without a snapshot, and nil there keeps the old behaviour.
            (prim-or-ref acc attr-type
                         {:min  (or (get *element-min* main-path)
                                    (some-> (:min main-attr) str parse-long))
                          :path main-path}))))))))

;; ---------------------------------------------------------------------------
;; attr->value-schema-patch
;; ---------------------------------------------------------------------------

(defn- new-field?
  "Is this acc for a new field (mu/assoc) vs an existing one (mu/update)?
   Prefers explicit :new-field? flag, falls back to :sch nil check."
  [acc]
  (if (contains? acc :new-field?)
    (:new-field? acc)
    (nil? (:sch acc))))

(defn- wrap-sequential-form
  "Shared logic for attr-max '*' and numeric max: wraps in sequential.
   New fields (mu/assoc): emit [:sequential ...] wrapping the value form.
   Existing fields (mu/update): emit mu/update-properties to set :max if needed."
  [acc new-acc max-val]
  (if (new-field? acc)
    ;; Nothing was computed for the element, so there is no child to wrap.
    ;; A bare [:sequential] is not a valid schema; leaving the form empty lets
    ;; create-new-child-schema skip the field instead of emitting one.
    (if (empty? (:form new-acc))
      new-acc
      ;; A repeating primitive admits nil. An occurrence carrying only
      ;; id/extensions has no value, and both wire formats hold its place with a
      ;; null in the value array while the id/extensions go to the same index of
      ;; the parallel _field array (Timing.event, Patient.name.given, ...).
      (let [child-forms (if (:primitive? new-acc)
                          [`[:maybe ~@(:form new-acc)]]
                          (:form new-acc))]
        (assoc new-acc :form (if max-val
                               [`[:sequential {:max ~max-val} ~@child-forms]]
                               [`[:sequential ~@child-forms]]))))
    (if max-val
      (assoc new-acc :form (conj (vec (:form new-acc))
                                 `(~'mu/update-properties ~'merge {:max ~max-val})))
      new-acc)))

(defn attr->value-schema-patch [acc id attr-type {attr-max :max :as main-attr} sub-elements main-path]
  (let [fixed-k (or (first (filter #(str/starts-with? (name %) "fixed") (keys main-attr)))
                    (when (if (fn? *primitive-pattern-as-fixed*)
                            (*primitive-pattern-as-fixed* main-attr)
                            *primitive-pattern-as-fixed*)
                      (first (filter #(and (str/starts-with? (name %) "pattern") (not (coll? (get main-attr %))))
                                     (keys main-attr)))))
        fixed-v (when fixed-k (get main-attr fixed-k))
        computed-acc (if fixed-v
                       {:sch [:enum {} fixed-v], :form [`[:enum {} ~fixed-v]], :fixed-enum? true}
                       (compute-element-patch acc id attr-type main-attr sub-elements main-path))
        new-acc (if (*recursive-references* main-path)
                  (let [ref (str "#" (str/join "." main-path))
                        sch [:lazy-ref ref]]
                    (swap! *local-registry* assoc ref {:form (first (:form computed-acc))
                                                            :forms (vec (:form computed-acc))
                                                            :sch  (:sch computed-acc)})
                    {:sch sch, :form [sch]})
                  computed-acc)]
    (case attr-max
      "*"  (wrap-sequential-form acc new-acc nil)
      "1"  (if (and (not (new-field? acc)) (shape/seq-field? (:field-info acc)))
             ;; Existing sequential constrained to max=1: keep sequential, set :max 1
             (wrap-sequential-form acc new-acc 1)
             new-acc)
      "0"  nil
      nil  (if (and (new-field? acc) (:contentReference main-attr))
             ;; Content references with unset max inherit from base (typically "*").
             ;; Wrap in sequential so the array nature is preserved.
             (wrap-sequential-form acc new-acc nil)
             new-acc)
      ;; numeric max > 1
      (wrap-sequential-form acc new-acc (parse-long attr-max)))))

;; ---------------------------------------------------------------------------
;; Child schema update/create
;; ---------------------------------------------------------------------------

(defn- update-existing-child-schema [old-acc k attr-type main-attr props sub-elements main-path sub-sch field-info]
  (let [is-seq? (or (shape/seq-field? field-info)
                    (and (nil? field-info) sub-sch
                         (try (= :sequential (m/type (or (counted-sequential sub-sch) sub-sch)))
                              (catch Exception _ false))))
        ;; Below the root there is no field-info, so a sliced element is known
        ;; by its slicing record instead; threading `(mu/update sch 0 ...)` onto
        ;; its :multi would add an arm nothing dispatches to.
        is-sliced? (or (shape/sliced? field-info)
                       (:multi? (some-> *slicings* deref (get (str/join "." main-path)))))
        inner-sch (unwrap-sequential sub-sch)
        ;; unwrap-sequential hid the :maybe of a repeating primitive, so the
        ;; emitted mu/update needs an extra level to land on the primitive
        ;; instead of replacing the :maybe with it.
        maybe-inner? (and is-seq? sub-sch
                          (try (= :maybe (m/type (mu/get sub-sch 0)))
                               (catch Exception _ false)))
        ;; When inner schema is a FHIR primitive (e.g. :string for code),
        ;; sub-elements like extension belong on the _field companion,
        ;; not on the primitive value itself. Skip deep patching.
        inner-primitive? (and inner-sch
                              (try (some? (:fhir/primitive (m/properties inner-sch)))
                                   (catch Exception _ false))
                              (some #(> (count (:path %)) (count main-path)) sub-elements))]
    ;; When field is already sliced (:multi), or inner schema is a primitive
    ;; with sub-elements, skip sub-element patching.
    (if (or is-sliced? inner-primitive?)
      (if (seq props)
        (-> old-acc
            (update :form conj `(~'mu/update-entry-properties ~k merge ~props)))
        old-acc)
      (let [seq-max (when (and *max-on-sequence* is-seq?
                               (not (contains? #{nil "*" "0"} (some-> (:max main-attr) str))))
                      (parse-long (str (:max main-attr))))
            {_new-sub-sch :sch new-sub-form :form :as sub-acc}
            (attr->value-schema-patch {:sch inner-sch, :form [], :field-info field-info, :new-field? false}
                                      (:id main-attr) attr-type (cond-> main-attr seq-max (dissoc :max))
                                      sub-elements main-path)
            ;; ref-kw: prefer shape, fall back to malli introspection
            ref-kw (or (:ref-kw field-info)
                       (when inner-sch
                         (let [typ (try (m/type inner-sch) (catch Exception _ nil))]
                           (when (#{:ref :lazy-ref} typ)
                             (let [raw (first (m/children inner-sch))]
                               (when (keyword? raw) raw))))))
            ;; contentReference fields (like Questionnaire.item) need dereferencing
            ;; but shouldn't be tracked in *references-atom*
            needs-deref? (or ref-kw (shape/content-ref? field-info))]
    (if sub-acc
      (let [;; A declared-type override made the inherited ref irrelevant here;
            ;; the declared type's keyword was already recorded in patch-element.
            _ (when (and ref-kw (not (:type-override? sub-acc)))
                (swap! *references-atom* conj ref-kw))
            update-form-entry
            `(~'mu/update ~k (~'fn [~'sch]
                                    ~(let [target (if is-seq? 'inner-sch 'sch)
                                           update-expr (cond
                                                         ;; The differential declared a type that
                                                         ;; differs from the inherited one: the
                                                         ;; (-> (base-X) ...) thread replaces the
                                                         ;; inherited schema outright. Keep it
                                                         ;; verbatim (never re-thread from target)
                                                         ;; and flatten trailing forms onto it.
                                                         (:type-override? sub-acc)
                                                         (let [inner (first new-sub-form)]
                                                           (if (= 1 (count new-sub-form))
                                                             inner
                                                             `(~'-> ~@(rest inner) ~@(rest new-sub-form))))

                                                         (seq? (first new-sub-form))
                                                         (let [inner (first new-sub-form)
                                                               single-thread? (and (= (count new-sub-form) 1) (= '-> (first inner)))]
                                                           (if needs-deref?
                                                             (if single-thread?
                                                               (let [[_ _base & steps] inner]
                                                                 `(~'-> ~target (~'m/schema ~'options) ~'m/deref ~@steps))
                                                               `(~'-> ~target (~'m/schema ~'options) ~'m/deref ~@new-sub-form))
                                                             (if single-thread?
                                                               (let [[_ _base & steps] inner]
                                                                 `(~'-> ~target ~@steps))
                                                               `(~'-> ~target ~@new-sub-form))))
                                                         ;; Non-seq form (bare vector like [:or ...]) — use directly as replacement
                                                         :else
                                                         (first new-sub-form))]
                                       (cond
                                         maybe-inner?
                                         `(~'mu/update ~'sch 0
                                           (~'fn [~'maybe-sch]
                                            (~'mu/update ~'maybe-sch 0
                                             (~'fn [~'inner-sch] ~update-expr))))

                                         is-seq?
                                         `(~'mu/update ~'sch 0 (~'fn [~'inner-sch] ~update-expr))

                                         :else update-expr))))
            acc1 (if (seq new-sub-form)
                   (update old-acc :form conj update-form-entry)
                   old-acc)
            acc2 (if-some [entry-props (entry-props-to-merge props (:fixed-enum? sub-acc))]
                   (update acc1 :form conj `(~'mu/update-entry-properties ~k merge ~entry-props))
                   acc1)]
        (cond-> acc2
          seq-max (update :form conj
                          (if (counted-sequential sub-sch)
                            `(~'mu/update ~k (~'fn [~'sch] (~'mu/update ~'sch 0 (~'fn [~'seq-sch] (~'mu/update-properties ~'seq-sch ~'merge {:max ~seq-max})))))
                            `(~'mu/update ~k (~'fn [~'sch] (~'mu/update-properties ~'sch ~'merge {:max ~seq-max})))))))
      (-> old-acc
          (update :form conj `(~'mu/dissoc ~k))
          (update :shape shape/dissoc-field k)))))))
(defn- create-new-child-schema [old-acc k attr-type main-attr props sub-elements main-path]
  (if-some [{new-sub-sch :sch new-sub-form :form primitive? :primitive? fixed-enum? :fixed-enum?}
            (attr->value-schema-patch {:sch nil, :form [], :new-field? true}
                                      (:id main-attr) attr-type main-attr sub-elements main-path)]
    (if (empty? new-sub-form)
      ;; No schema to add (e.g. nil type code constraining an existing field).
      ;; Only apply property changes if any.
      (if (not-empty props)
        (update old-acc :form conj `(~'mu/update-entry-properties ~k ~'merge ~props))
        old-acc)
      (do (assert (<= (count new-sub-form) 1))
          (let [element-kw (lookup-schema-kw "Element")
                value-form (first new-sub-form)
                ;; A repeating primitive needs a positionally-parallel companion:
                ;; _given[i] carries the id/extensions of given[i]. An occurrence
                ;; with a value and no id/extensions holds its place in the
                ;; companion with a null, so the companion admits nil exactly as
                ;; the value array does.
                repeating? (and (vector? value-form) (= :sequential (first value-form)))
                under-form (if repeating?
                             [:sequential [:maybe [:ref element-kw]]]
                             [:ref element-kw])
                entry-props (entry-props-to-merge props fixed-enum?)]
            (swap! *references-atom* conj element-kw)
            (-> old-acc
                (update :form conj `(~'mu/assoc ~k ~value-form))
                (cond-> entry-props
                  (update :form conj `(~'mu/update-entry-properties ~k ~'merge ~entry-props)))
                (cond-> primitive?
                  (update :form conj
                          `(~'mu/assoc ~(underscore-attr k) ~under-form)
                          `(~'mu/optional-keys [~(underscore-attr k)])))
                (update :shape shape/assoc-field k
                        (if-let [union-types (::type-union attr-type)]
                          ;; A polymorphic slot has no single value schema to
                          ;; read a ref off, so record the default arm's type
                          ;; explicitly: a later differential that restates the
                          ;; element with no type code resolves the slot through
                          ;; this :ref-kw.
                          (let [default-type (first union-types)]
                            (assoc (shape/field-info default-type (:max main-attr)
                                                     (lookup-schema-kw (:code default-type)))
                                   :multi-typed? true
                                   :type-codes (mapv :code union-types)))
                          (let [ref-kw (when (and (vector? new-sub-sch)
                                                  (= :lazy-ref (first new-sub-sch))
                                                  (keyword? (second new-sub-sch)))
                                         (second new-sub-sch))
                                content-ref? (and (not ref-kw)
                                                  (vector? new-sub-sch)
                                                  (= :lazy-ref (first new-sub-sch))
                                                  (string? (second new-sub-sch)))]
                            (cond-> (shape/field-info attr-type (:max main-attr) ref-kw)
                              content-ref? (assoc :content-ref? true)))))))))
    old-acc))

;; ---------------------------------------------------------------------------
;; apply-element-patch
;; ---------------------------------------------------------------------------

(defn- extract-extension-value-type
  "For extension slices, extract the value[x] type code from sub-elements.
   Returns the type code (e.g. \"Coding\") if the slice has a simple value[x]
   with a complex (non-primitive) type, nil otherwise."
  [sub-elements main-path]
  (let [value-elem (first (filter (fn [{:keys [path]}]
                                    (and (> (count path) (count main-path))
                                         (let [last-seg (last path)]
                                           (and (string? last-seg)
                                                (str/starts-with? last-seg "value")))))
                                  sub-elements))
        code (when value-elem (-> value-elem :type first :code))]
    (when (and code (not (fhir-primitives code)))
      code)))

(defn- extract-extension-primitive-value-type
  "Like `extract-extension-value-type` but returns the value[x] type code when it IS a FHIR
   primitive (e.g. \"string\" for a `text` sub-extension). Lets an inline primitive value[x]
   slice collapse to a value-key'd primitive instead of retaining the full Extension (with all
   value[x] variants). Mirrors the complex-type collapse so primitive and complex slices are
   generated consistently."
  [sub-elements main-path]
  (let [value-elem (first (filter (fn [{:keys [path]}]
                                    (and (> (count path) (count main-path))
                                         (let [last-seg (last path)]
                                           (and (string? last-seg)
                                                (str/starts-with? last-seg "value")))))
                                  sub-elements))
        code (when value-elem (-> value-elem :type first :code))]
    (when (and code (fhir-primitives code))
      code)))

(defn- prepare-slice-context
  "Shared setup for both extension and non-extension slice processing."
  [_old-acc k attr-type main-attr sub-elements main-path base-sch min-val props slice-name]
  (let [base-field-kw (let [kn (name k)]
                        (when-let [idx (str/index-of kn ":")]
                          (keyword (subs kn 0 idx))))
        effective-k (keyword (str/replace slice-name "[x]" "X"))
        url-val (or (first (keep :fixedUri sub-elements))
                    (first (:profile attr-type)))
        base-field-name (or base-field-kw k)
        is-extension? (= base-field-name :extension)
        opt? (or (not min-val) (zero? min-val))
        type-props (if is-extension?
                     (cond-> {:fhir/extension true :optional opt?}
                       ;; :url is written verbatim as extension.url, which must not
                       ;; carry the |version a profile canonical may pin.
                       url-val (assoc :url (strip-canonical-version url-val))
                       (:code attr-type) (assoc :fhir/extension-value-type (:code attr-type)))
                     (cond-> {:fhir/slice-name slice-name :optional opt?}
                       url-val (assoc :url url-val)))
        ;; For extension slices with a complex value[x] type (e.g. Coding),
        ;; emit the bare value type ref instead of wrapping in Extension.
        bare-value-code (when is-extension?
                          (extract-extension-value-type sub-elements main-path))
        ;; An inline primitive value[x] slice (e.g. text -> valueString): collapse it the same
        ;; way as a complex slice instead of retaining the full Extension (all value[x] variants).
        prim-value-code (when (and is-extension? (not bare-value-code))
                          (extract-extension-primitive-value-type sub-elements main-path))
        ;; Compute value-key from the value[x] type code so the transformer knows which key to
        ;; extract from FHIR JSON extension entries (e.g. :valueCoding / :valueString). Set for
        ;; both complex and inline-primitive slices; profile-based primitive extensions get theirs
        ;; via profile-value-key detection below (which also wraps in sequential).
        value-key-kw (when-let [c (or bare-value-code prim-value-code)]
                       (keyword (str "value" (str/upper-case (subs c 0 1)) (subs c 1))))
        final-props (cond-> (merge props type-props)
                      value-key-kw (assoc :fhir/value-key value-key-kw))
        {new-sub-sch :sch new-sub-form :form}
        (cond
          bare-value-code
          ;; Emit bare value type: skip Extension wrapping, use the value type directly.
          ;; Wrap in [:sequential ...] when max > 1.
          (let [value-kw (lookup-schema-kw bare-value-code)
                _ (swap! *references-atom* conj value-kw)
                attr-max (:max main-attr)
                max-val (when (and attr-max (not= attr-max "*") (not= attr-max "0"))
                          (parse-long attr-max))]
            ;; Always wrap in sequential for extension slices — the Clojure-native
            ;; representation uses vectors even for max=1.
            {:sch [:sequential [:lazy-ref value-kw]]
             :form [(if max-val
                      `[:sequential {:max ~max-val} [:ref ~value-kw]]
                      `[:sequential [:ref ~value-kw]])]})

          prim-value-code
          ;; Emit the primitive value schema directly (value-key'd), dropping the Extension
          ;; wrapper and its unused value[x] siblings. Sequential to match the slice convention.
          (let [prim-sch (get fhir-primitives prim-value-code)
                attr-max (:max main-attr)
                max-val (when (and attr-max (not= attr-max "*") (not= attr-max "0"))
                          (parse-long attr-max))]
            {:sch (if max-val [:sequential {:max max-val} prim-sch] [:sequential prim-sch])
             :form [(if max-val
                      `[:sequential {:max ~max-val} ~prim-sch]
                      `[:sequential ~prim-sch])]})

          :else
          ;; Filter sub-elements to only those belonging to this slice.
          ;; Without this filter, sub-elements from all slices (e.g. both
          ;; component:systolic and component:diastolic) are mixed together,
          ;; and per-slice constraints are lost.
          (let [slice-prefix main-path
                slice-sub-elements (into [] (filter (fn [{:keys [path]}]
                                                      (let [pc (count path)
                                                            sc (count slice-prefix)]
                                                        (or (= path slice-prefix)
                                                            (and (> pc sc)
                                                                 (= (subvec path 0 sc) slice-prefix))))))
                                         sub-elements)
                has-deeper? (some #(> (count (:path %)) (count main-path)) slice-sub-elements)
                ;; When the type code is nil (inherited from base), attr->value-schema-patch
                ;; returns acc unchanged because compute-element-patch's nil dispatch is a no-op.
                ;; For slices with deeper sub-elements, use patch-with-sub-elements directly
                ;; to apply the sub-element constraints on the base schema.
                inner-sch (unwrap-sequential base-sch)
                result (if (and (nil? (:code attr-type)) has-deeper? inner-sch)
                         (patch-with-sub-elements {:sch inner-sch, :form [], :new-field? false}
                                                  slice-sub-elements main-path)
                         (attr->value-schema-patch {:sch inner-sch, :form [], :new-field? false}
                                                   (:id main-attr) attr-type main-attr slice-sub-elements main-path))]
            result))
        new-sch (or new-sub-sch [:any])
        ;; Resolve profile keyword for override-form and primitive extension detection
        ;; A profile no schema will exist for degrades the slice to the element's
        ;; own type: it keeps its :url discriminator but loses the profile's
        ;; narrowing. Emitting the unresolvable keyword would make the file fail
        ;; to load.
        profile-kw (when-let [profile (first (:profile attr-type))]
                     (or (profile-canonical-kw profile)
                         (let [degraded (when-let [code (:code attr-type)]
                                          (lookup-schema-kw code))]
                           (when *unresolved-profiles*
                             (swap! *unresolved-profiles* conj
                                    {:profile profile
                                     :from *current-definition*
                                     :degraded-to degraded}))
                           degraded)))
        ;; For profile-based extension slices (no value[x] in sub-elements), read the
        ;; value key off the resolved extension schema so the transformer can fold the
        ;; entry down to its bare value.
        profile-sch-props (when (and is-extension? profile-kw (not value-key-kw))
                            (let [entry (get @*schema-atom* profile-kw)
                                  resolved-sch (:sch entry)]
                              (when resolved-sch
                                (try (m/properties resolved-sch) (catch Exception _ nil)))))
        profile-primitive? (boolean (:fhir/primitive-extension profile-sch-props))
        ;; A primitive extension states its type in :fhir/primitive; a complex-valued one
        ;; (Reference, CodeableConcept, Address, Coding, ...) already carries the key
        ;; itself. :complex marks a nested-extension definition, which has no single bare
        ;; value and so keeps its whole-entry representation.
        profile-value-key (when profile-sch-props
                            (if profile-primitive?
                              (when-let [prim-code (:fhir/primitive profile-sch-props)]
                                (keyword (str "value" (str/upper-case (subs prim-code 0 1))
                                              (subs prim-code 1))))
                              (let [vk (:fhir/value-key profile-sch-props)]
                                (when (and vk (not= :complex vk)) vk))))
        final-props (if profile-value-key
                      (assoc final-props :fhir/value-key profile-value-key)
                      final-props)
        override-form (when profile-kw
                        (swap! *references-atom* conj profile-kw)
                        ;; Primitive profile extensions keep the established
                        ;; always-sequential convention. Complex-valued ones follow the
                        ;; slice's own max, so a 0..1 slice folds to a bare value rather
                        ;; than a one-element vector.
                        (let [slice-repeating? (let [attr-max (:max main-attr)]
                                                 (or (= "*" attr-max)
                                                     (when-let [n (and (string? attr-max)
                                                                       (parse-long attr-max))]
                                                       (> n 1))))
                              is-sequential? (or profile-primitive?
                                                 (and profile-value-key slice-repeating?)
                                                 (if (vector? new-sub-sch)
                                                   (= :sequential (first new-sub-sch))
                                                   (= :sequential (try (m/type new-sub-sch) (catch Exception _ nil)))))]
                          (if is-sequential?
                            `[:sequential [:ref ~profile-kw]]
                            `[:ref ~profile-kw])))
        update-fn-form `(~'fn [~'existing]
                              ~(if override-form
                                 override-form
                                 (if (and (seq new-sub-form) (seq? (first new-sub-form)))
                                   (let [inner (first new-sub-form)]
                                     (if (and (= (count new-sub-form) 1) (= '-> (first inner)))
                                       inner
                                       `(~'-> ~'existing ~@new-sub-form)))
                                   (first new-sub-form))))
        ;; For extension slices, extract the assoc value from the update-fn body
        ;; when it's a -> thread that constructs the value from scratch.
        ;; When override-form is present, always use assoc since the field may
        ;; not exist on the base schema (e.g. Element base for complex extensions).
        ;; For multi-form extension slices (complex extensions with sub-extensions),
        ;; build a threading form from the base Extension schema.
        base-ext-ref-kw (when (and is-extension? (not override-form))
                          (let [inner-sch (unwrap-sequential base-sch)]
                            (when inner-sch
                              (let [t (try (m/type inner-sch) (catch Exception _ nil))]
                                (when (#{:ref :lazy-ref} t)
                                  (let [raw (first (m/children inner-sch))]
                                    (when (keyword? raw) raw)))))))
        assoc-form (cond
                     ;; Bare value extension (complex): use the value ref directly
                     bare-value-code
                     (first new-sub-form)
                     ;; Profile override: use the override form
                     (and is-extension? override-form)
                     override-form
                     ;; Thread-based extension: extract assoc value from threading form
                     (and is-extension? (seq new-sub-form) (seq? (first new-sub-form)))
                     (let [inner (first new-sub-form)]
                       (if (and (= (count new-sub-form) 1) (= '-> (first inner)))
                         inner
                         ;; Multi-form case: wrap sub-forms in a thread starting from
                         ;; the base Extension schema (resolved via base-fn or ref)
                         (when base-ext-ref-kw
                           (let [base-fn (kw->base-fn-form base-ext-ref-kw)]
                             `(~'-> ~base-fn (~'m/schema ~'options) ~'m/deref ~@new-sub-form))))))]
    {:effective-k effective-k
     :base-field-name base-field-name
     :is-extension? is-extension?
     :final-props final-props
     :new-sub-sch new-sub-sch
     :new-sub-form new-sub-form
     :new-sch new-sch
     :override-form override-form
     :assoc-form assoc-form
     :update-fn-form update-fn-form}))

(defn- apply-keyed-update
  "Apply a slice update to a key: emit form + update sch. Shared by extension slices and fallback.
   Uses mu/assoc when assoc-form or override-form is present, mu/update otherwise."
  [old-acc effective-k update-fn-form _new-sch final-props assoc-form]
  (-> old-acc
      (update :form conj (if assoc-form
                           `(~'mu/assoc ~effective-k ~assoc-form)
                           `(~'mu/update ~effective-k ~update-fn-form)))
      (cond-> (not-empty final-props)
        (update :form conj `(~'mu/update-entry-properties ~effective-k ~'merge ~final-props)))
      (update :shape shape/assoc-field effective-k
              {:type "Extension" :fhir/extension true})))
(defn- apply-extension-slice
  "Extension slices: assoc directly on the parent map as sibling keys."
  [old-acc {:keys [effective-k final-props new-sch update-fn-form override-form assoc-form]}]
  (apply-keyed-update old-acc effective-k update-fn-form new-sch final-props (or override-form assoc-form)))

(defn- slice-arm-form
  "Build the constrained arm schema form from prepare-slice-context output."
  [new-sub-form]
  (let [slice-forms (if (and (= (count new-sub-form) 1)
                             (seq? (first new-sub-form))
                             (= '-> (first (first new-sub-form))))
                      (let [[_ _base & steps] (first new-sub-form)] steps)
                      new-sub-form)
        is-replacement? (and (= (count slice-forms) 1) (not (seq? (first slice-forms))))]
    {:slice-forms slice-forms
     :is-replacement? is-replacement?
     :arm-form (cond
                 is-replacement? (first slice-forms)
                 (seq slice-forms) `(~'-> ~'base-arm ~@slice-forms)
                 :else 'base-arm)}))

(defn- merge-slice-into-multi-form
  "Emit form code that adds or replaces one multi arm on an already-sliced field.
   Reconstructs the multi from children (mu/assoc treats vector dispatch keys as paths).
   If the live field is not yet a multi (shape marked sliced but sch is still the
   element map), wraps it as open multi with a default arm first.

   Note: do not use `->` to thread into an `(fn …)` form — macroexpansion becomes
   `(fn x [inner] …)` which is a syntax error."
  [base-k dispatch-value arm-form is-sequential?]
  (let [ensure-body
        `(~'let [~'inner (~'-> ~'inner (~'m/schema ~'options) ~'m/deref)
                 ~'multi (~'if (= :multi (~'m/type ~'inner))
                           ~'inner
                           (~'m/schema [:multi {:closed false}
                                        [:malli.core/default ~'inner]]
                                       ~'options))
                 ~'props (~'or (~'m/properties ~'multi) {})
                 ~'kids (~'vec (~'m/children ~'multi))
                 ;; m/children of :multi are [dispatch-key props schema] triples;
                 ;; the schema is the third element. Reading the second returned
                 ;; the (usually nil) props, so the base arm silently fell back
                 ;; to the bare [:map {:closed false}] vector, which carries no
                 ;; registry and cannot host [:ref ...] constraints.
                 ~'base-arm (~'or (~'some (~'fn [~'c]
                                            (~'when (= ~dispatch-value (~'first ~'c))
                                              (~'nth ~'c 2)))
                                          ~'kids)
                                  (~'some (~'fn [~'c]
                                            (~'when (= :malli.core/default (~'first ~'c))
                                              (~'nth ~'c 2)))
                                          ~'kids)
                                  [:map {:closed false}])
                 ~'arm ~arm-form
                 ~'idx (~'first (~'keep-indexed (~'fn [~'i ~'c]
                                                  (~'when (= ~dispatch-value (~'first ~'c)) ~'i))
                                                ~'kids))
                 ~'kids' (~'if ~'idx
                           (~'assoc ~'kids ~'idx [~dispatch-value ~'arm])
                           (~'conj ~'kids [~dispatch-value ~'arm]))]
           (~'m/schema (~'into [:multi ~'props] ~'kids') ~'options))]
    (if is-sequential?
      `(~'mu/update ~base-k
                    (~'fn [~'sch]
                      (~'let [~'inner (~'mu/get ~'sch 0)]
                        [:sequential ~ensure-body])))
      `(~'mu/update ~base-k
                    (~'fn [~'inner] ~ensure-body)))))

;; ---------------------------------------------------------------------------
;; Inherited slicings
;;
;; A derived profile restating or adding a slice of a slicing its base declared
;; used to get an arm keyed by what the derived differential alone can say, so
;; the inherited dispatch never selected it. The base's record of the slicing
;; (`*slicings*`, written by flush-own-slicings) lets the derived walk rebuild
;; the :multi under the keys the base already routes to.
;; See doc/inherited-slices-and-slice-counts.md section 3.
;; ---------------------------------------------------------------------------

(defn- slicing-element-id
  "Snapshot element id of the element a slice at `slice-path` slices: the path
   with the slice name stripped from its last segment and enclosing slice names
   kept."
  [slice-path]
  (str/join "." (conj (pop slice-path) (clean-path-segment (peek slice-path)))))

(defn- live-map-schema
  "Step a live schema down to the :map an element's children hang off."
  [sch]
  (loop [s sch n 0]
    (when (and s (< n 8))
      (case (m/type s)
        (:ref :lazy-ref) (recur (m/deref s) (inc n))
        (:sequential :maybe) (recur (mu/get s 0) (inc n))
        :and (when-let [c (counted-sequential s)] (recur c (inc n)))
        :map s
        nil))))

(defn- multi-arm
  "The arm schema stored under key `k` in a live :multi, or nil."
  [multi k]
  (some (fn [[k' _ s]] (when (= k k') s)) (m/children multi)))

(defn- live-sliced-field
  "The live [:sequential [:multi ...]] the base compiled for the sliced element
   `element-id`, reached from the definition's live base schema segment by
   segment: a key steps into a child, a `name:slice` segment steps into the
   enclosing record's arm for that slice. Nil when any step fails; the caller
   then falls back to the record's :element-sch and reports it."
  [element-id]
  (try
    (when-let [root (some-> *live-base-sch* deref)]
      (let [[root-name & segs] (str/split element-id #"\.")]
        (loop [sch root segs segs id-prefix root-name]
          (when-let [parent (live-map-schema sch)]
            (let [seg (first segs)
                  idx (str/index-of seg ":")
                  nm (if idx (subs seg 0 idx) seg)
                  field (mu/get parent (keyword nm))
                  field-id (str id-prefix "." nm)]
              (cond
                (nil? field) nil
                (nil? (next segs)) field
                :else
                (let [next-sch (if idx
                                 (let [slice (subs seg (inc idx))
                                       arm (some #(when (= slice (:slice-name %)) %)
                                                 (:arms (get @*slicings* field-id)))
                                       multi (when arm (mu/get (or (counted-sequential field) field) 0))]
                                   (when (and multi (= :multi (m/type multi)))
                                     (multi-arm multi (:key arm))))
                                 field)]
                  (when next-sch
                    (recur next-sch (next segs)
                           (cond-> field-id idx (str ":" (subs seg (inc idx)))))))))))))
    (catch Exception _ nil)))

(defn- inherited-slice-site
  "What the derived walk knows about a slice whose element an ancestor sliced:
   {:record :element-id :arm :base-sch}, where :arm is the record's arm when the
   slice restates one (nil for an added slice) and :base-sch the live inherited
   arm the slice body is computed against (the default arm for an added slice).
   Nil when the gate is off, the slicing has a group of its own in this
   definition, no record exists, or the record declined its :multi on a field
   that does not repeat, where direct threading still describes the one value.
   {:unsupported reason} for a declined :multi on a repeating field, where
   threading would apply one slice's constraints to every occurrence."
  [old-acc base-field-kw main-path slice-name]
  (when (and *rebuild-inherited-slicings* *slicings* base-field-kw
             (not (#{:extension :modifierExtension} base-field-kw)))
    (let [pending (get-in old-acc [:pending-slicing base-field-kw])
          element-id (slicing-element-id main-path)
          record (when-not (and pending (not (:inherited? pending)))
                   (get @*slicings* element-id))]
      (when record
        (let [arm (some #(when (= slice-name (:slice-name %)) %) (:arms record))]
          (cond
            (:multi? record)
            (let [field (live-sliced-field element-id)
                  field (or (counted-sequential field) field)
                  multi (when (and field (= :sequential (m/type field)))
                          (let [c (mu/get field 0)] (when (= :multi (m/type c)) c)))
                  arm-sch (some-> multi (multi-arm (if arm (:key arm) :malli.core/default)))]
              {:record record
               :element-id element-id
               :arm arm
               :base-sch (or arm-sch (:element-sch record))
               :element-sch-fallback? (and (nil? arm-sch) (boolean (or arm (:default? record))))})

            (:field-is-sequential? record)
            {:unsupported :no-multi-repeating :element-id element-id}))))))

(defn- apply-inherited-slice
  "Collect one restated or added slice into the pending group of an inherited
   slicing; flush-inherited-group emits it."
  [old-acc {:keys [record element-id arm unsupported element-sch-fallback?]}
   sub-elements main-path slice-name {:keys [base-field-name new-sub-form]}]
  (cond
    unsupported
    (do (report-uncompiled-slice! element-id slice-name unsupported)
        old-acc)

    :else
    (do
      (when element-sch-fallback?
        (report-uncompiled-slice! element-id slice-name :element-sch-fallback))
      (update-in old-acc [:pending-slicing base-field-name]
                 (fn [group]
                   (update (or group {:inherited? true
                                      :record record
                                      :element-id element-id
                                      :slices []})
                           :slices conj
                           {:slice-name slice-name
                            :arm arm
                            :sub-elements sub-elements
                            :slice-path main-path
                            :form new-sub-form}))))))

(defn- flush-inherited-group
  "Rebuild an inherited slicing's :multi: restated slices replace the inherited
   arm in place under its inherited key, added slices follow in differential
   order, and the dispatch is the inherited one unless the hook has to be asked
   again (a restated slice names narrower profiles, or a slice was added).

   Falls back, reporting to `*uncompiled-slices*`, when the merged group cannot
   be dispatched with the inherited keys (the hook declines the merged list,
   the kept discriminators change, or a key collides): restated arms still
   replace theirs in place under the inherited dispatch, so what the base
   routes to the slice is held to the narrower profile; added slices are
   dropped, and a restated slice whose narrower profile the dispatch cannot
   reach is reported beside them."
  [acc base-k {:keys [record element-id slices]}]
  (let [{:keys [arms discriminators raw-discriminators keep-idx element-sch default?
                counted? required?]} record
        report (fn [slice reason] (report-uncompiled-slice! element-id (:slice-name slice) reason))
        wildcard? (boolean (some wildcard-exists? raw-discriminators))
        usable (into []
                     (keep (fn [{:keys [arm sub-elements slice-path slice-name] :as slice}]
                             (let [derived (extract-dispatch-value discriminators sub-elements slice-path slice-name)]
                               (cond
                                 (and arm (:collided? arm)) (do (report slice :collided-restated) nil)
                                 (and (nil? arm) (not default?)) (do (report slice :closed-slicing) nil)
                                 (and (nil? arm) wildcard?) (do (report slice :wildcard-group) nil)
                                 arm (let [cands (mapv (fn [new old] (or new old))
                                                       (:profile-candidates derived)
                                                       (:profile-candidates arm))]
                                       (assoc slice :cands cands
                                              :changed? (not= cands (:profile-candidates arm))))
                                 :else (assoc slice :derived derived)))))
                     slices)]
    (if (empty? usable)
      acc
      (let [restated (into {} (comp (filter :arm) (map (juxt :slice-name identity))) usable)
            added (into [] (remove :arm) usable)
            base-arms (mapv (fn [a]
                              (if-let [r (restated (:slice-name a))]
                                (-> a
                                    (assoc :profile-candidates (:cands r))
                                    (into (remove (comp nil? val)) (slice-cardinality r)))
                                a))
                            arms)
            added-arms (mapv (fn [{:keys [derived slice-name] :as s}]
                               (merge {:slice-name slice-name
                                       :dispatch-value (:dispatch-value derived)
                                       :profile-candidates (:profile-candidates derived)
                                       :exists-underivable? (boolean (:exists-underivable? derived))
                                       :this-path (:this-path derived)}
                                      (slice-cardinality s)))
                             added)
            all-arms (into base-arms added-arms)
            ;; Only a profile, type or $this discriminator hands the arms to
            ;; the driver hook, so only then can a changed arm list change the
            ;; dispatch; a value or exists dispatch reads the instance alone.
            arm-dependent? (boolean (some (fn [{:keys [type path]}]
                                            (or (#{"profile" "type"} type) (= "$this" path)))
                                          discriminators))
            need-rebuild? (and arm-dependent?
                               (or (seq added-arms) (boolean (some :changed? (vals restated)))))
            {rebuilt-form :form new-keep :keep-idx} (when need-rebuild?
                                                      (make-dispatch-form discriminators element-sch all-arms))
            keep* (if need-rebuild? new-keep keep-idx)
            ks (when keep* (dispatch-arm-keys discriminators all-arms keep*))
            new-ks (when ks (subvec ks (count arms)))
            ok? (boolean
                 (and ks
                      (or (not need-rebuild?) rebuilt-form)
                      (= keep* keep-idx)
                      (= (subvec ks 0 (count arms)) (mapv :key arms))
                      (not-any? keyword? new-ks)
                      (not-any? (set (map :key arms)) new-ks)
                      (or (empty? new-ks) (apply distinct? new-ks))))
            arm-expr (fn [k] `(~'arm ~k))
            arm-form (fn [slice base-expr]
                       (let [{:keys [arm-form is-replacement?]} (slice-arm-form (:form slice))]
                         (if is-replacement?
                           arm-form
                           `(~'let [~'base-arm ~base-expr] ~arm-form))))
            existing-entries
            (fn [replace?]
              (into []
                    (comp (remove :collided?)
                          (map (fn [{:keys [key slice-name]}]
                                 (let [r (restated slice-name)]
                                   [key (if (and r (replace? r))
                                          (arm-form r (arm-expr key))
                                          (arm-expr key))]))))
                    arms))
            touched? (set (map :slice-name usable))
            ;; The field is rebuilt whole, so a field that was counted is
            ;; unwrapped from its :and, and the new arms decide whether it is
            ;; counted again: a narrowed 0..1 slice becomes 1..1 here.
            emit (fn [dispatch-expr entries counted]
                   (let [multi-expr `(~'-> ~(if counted?
                                                `(~'mu/get (~'mu/get ~'sch 0) 0)
                                                `(~'mu/get ~'sch 0))
                                           (~'m/schema ~'options) ~'m/deref)
                         sequential-form `[:sequential
                                           [:multi {:dispatch ~(if (seq counted) 'dispatch dispatch-expr)}
                                            ~@entries
                                            ~@(when default?
                                                [[:malli.core/default (arm-expr :malli.core/default)]])]]]
                     `(~'mu/update
                       ~base-k
                       (~'fn [~'sch]
                        (~'let [~'multi ~multi-expr
                                ~'arm (~'fn [~'kk]
                                       (~'some (~'fn [[~'k2 ~'_ ~'s2]] (~'when (= ~'kk ~'k2) ~'s2))
                                        (~'m/children ~'multi)))]
                         ~(if (seq counted)
                            (counted-form dispatch-expr sequential-form counted element-id (:matcher (meta counted)))
                            sequential-form))))))
            counts-for (fn [arms* keep-idx*]
                         (when *compile-slice-counts*
                           (let [counted (counted-arms {:arms arms* :multi? true :field-is-sequential? true}
                                                       element-id touched?)
                                 matcher (when (seq counted)
                                           (make-matcher-form element-id discriminators element-sch arms* counted keep-idx*))]
                             (if (or matcher (empty? counted))
                               (with-meta counted {:matcher matcher})
                               (do (doseq [{:keys [slice-name]} counted]
                                     (when (touched? slice-name)
                                       (report-uncompiled-slice! element-id slice-name :count-no-matcher)))
                                   [])))))
            with-required (fn [acc counted]
                            (cond-> acc
                              (and (requires-field? element-id counted) (not required?))
                              (update :form conj
                                      `(~'mu/update-entry-properties ~base-k ~'merge {:optional false}))))
            inherited-dispatch `(~':dispatch (~'m/properties ~'multi))]
        (if ok?
          (let [merged (into (mapv #(dissoc % :changed?) base-arms)
                             (mapv (fn [a k] (assoc a :key k :routable? true :collided? false))
                                   added-arms new-ks))
                counted (counts-for merged keep*)]
            (record-slicing! element-id
                             (assoc record
                                    :arms merged
                                    :counted? (boolean (seq counted))
                                    :required? (or required? (requires-field? element-id counted))))
            (-> acc
                (update :form conj
                        (emit (if need-rebuild? rebuilt-form inherited-dispatch)
                              (into (existing-entries (constantly true))
                                    (mapv (fn [s k] [k (arm-form s (arm-expr :malli.core/default))])
                                          added new-ks))
                              counted))
                (with-required counted)))
          (do
            (doseq [s added] (report s :dispatch-declined))
            (doseq [s (vals restated) :when (:changed? s)] (report s :restated-unroutable))
            (if (empty? restated)
              acc
              (let [counted (counts-for base-arms keep-idx)]
                (record-slicing! element-id
                                 (assoc record
                                        :arms (mapv #(dissoc % :changed?) base-arms)
                                        :counted? (boolean (seq counted))
                                        :required? (or required? (requires-field? element-id counted))))
                (-> acc
                    (update :form conj
                            (emit inherited-dispatch (existing-entries (constantly true)) counted))
                    (with-required counted))))))))))

(defn- apply-non-extension-slice
  "Non-extension slices: collect into :pending-slicing, merge into an existing multi,
   or fall back to direct threading on the element schema."
  [old-acc base-sch sub-elements main-path slice-name
   {:keys [base-field-name effective-k final-props new-sub-sch new-sub-form new-sch update-fn-form]}]
  (let [base-k base-field-name]
    (if-let [pending (get-in old-acc [:pending-slicing base-k])]
      (let [{:keys [dispatch-value this-path exists-underivable? profile-candidates]}
            (extract-dispatch-value (:discriminators pending) sub-elements main-path slice-name)]
        (update-in old-acc [:pending-slicing base-k :slices] conj
                   {:slice-name slice-name
                    :dispatch-value dispatch-value
                    :this-path this-path
                    :exists-underivable? exists-underivable?
                    :profile-candidates profile-candidates
                    ;; Kept so flush can re-derive the arm key once every
                    ;; slice is known (expand-wildcard-exists).
                    :sub-elements sub-elements
                    :slice-path main-path
                    :sch new-sub-sch
                    :form new-sub-form}))
      ;; No pending-slicing: if the base field is already a multi (or parent shape
      ;; marked it sliced — profile-on-profile), add/replace one arm. Otherwise
      ;; fall back to direct threading on the element schema.
      ;; Only merge when base field is already a multi. shape/sliced? alone is not
      ;; enough: flush can mark sliced yet skip multi when dispatch is nil.
      (let [seq-multi (as-sequential-multi base-sch)
            is-base-seq? (boolean (or (when seq-multi (first seq-multi))
                                      (some-> (or (counted-sequential base-sch) base-sch)
                                              m/type (= :sequential))))
            {:keys [slice-forms is-replacement?]} (slice-arm-form new-sub-form)]
        (cond
          seq-multi
          (let [dv (standalone-dispatch-value sub-elements main-path slice-name)
                final-arm (if is-replacement?
                            (first slice-forms)
                            (if (seq slice-forms)
                              `(~'-> ~'base-arm ~@slice-forms)
                              'base-arm))]
            (-> old-acc
                (update :form conj (merge-slice-into-multi-form base-k dv final-arm (first seq-multi)))
                (update :shape shape/mark-sliced base-k)))

          :else
          (let [base-ref-kw (when base-sch
                              (let [t (try (m/type base-sch) (catch Exception _ nil))]
                                (when (#{:ref :lazy-ref} t)
                                  (let [raw (first (m/children base-sch))]
                                    (when (keyword? raw) raw)))))
                ;; A sequential base whose element is a ref cannot be threaded
                ;; directly: mu/assoc against an undereferenced [:ref ...] throws
                ;; ::index-out-of-bounds. The :multi path derefs via its unwrap
                ;; form; this one has to do the same.
                inner-ref? (boolean
                            (when is-base-seq?
                              (let [inner (try (mu/get base-sch 0) (catch Exception _ nil))]
                                (#{:ref :lazy-ref}
                                 (when inner (try (m/type inner) (catch Exception _ nil)))))))
                inner-thread (if inner-ref?
                               `[(~'m/schema ~'options) ~'m/deref ~@slice-forms]
                               (vec slice-forms))]
            (when base-ref-kw
              (swap! *references-atom* conj base-ref-kw))
            (if (seq slice-forms)
              (-> old-acc
                  (update :form conj
                          (if is-replacement?
                            `(~'mu/update ~base-k (~'fn [~'sch] ~(first slice-forms)))
                            (if is-base-seq?
                              `(~'mu/update ~base-k
                                            (~'fn [~'sch]
                                                  (~'mu/update ~'sch 0
                                                               (~'fn [~'inner]
                                                                     (~'-> ~'inner ~@inner-thread)))))
                              (if base-ref-kw
                                `(~'mu/update ~base-k
                                              (~'fn [~'sch]
                                                    (~'-> ~'sch
                                                          (~'m/schema ~'options)
                                                          ~'m/deref
                                                          ~@slice-forms)))
                                `(~'mu/update ~base-k
                                              (~'fn [~'sch]
                                                    (~'-> ~'sch ~@slice-forms))))))))
              ;; No slice forms and no multi host: skip
              old-acc)))))))

(defn- apply-regular-element
  "Non-slice element: update or create, then capture slicing info if present."
  [old-acc effective-k attr-type main-attr props sub-elements main-path sub-sch field-info]
  (let [res (if (or field-info sub-sch)
              (update-existing-child-schema old-acc effective-k attr-type main-attr props sub-elements main-path sub-sch field-info)
              (create-new-child-schema old-acc effective-k attr-type main-attr props sub-elements main-path))
        slicing (:slicing main-attr)
        has-resolve? (some #(and (:path %) (str/includes? (:path %) "resolve()"))
                           (:discriminator slicing))]
    (if (and slicing (not has-resolve?) (not (#{:extension :modifierExtension} effective-k)))
        (let [_ (when (some-> *slicings* deref (get (str/join "." main-path)))
                  (report-uncompiled-slice! (str/join "." main-path) nil :reslicing))
              raw-field-sch (mu/get (:sch res) effective-k)
              base-sch-for-slicing (unwrap-sequential raw-field-sch)
              field-is-sequential? (or (some-> (or (counted-sequential raw-field-sch) raw-field-sch)
                                               m/type (= :sequential))
                                       (shape/seq-field? field-info))
              [cleaned-form captured-base-form] (find-and-remove-base-form (vec (:form res)) effective-k)]
        (-> res
            (assoc :form cleaned-form)
            (assoc-in [:pending-slicing effective-k]
                      {:element-id (str/join "." main-path)
                       :discriminators (normalize-discriminators (:discriminator slicing))
                       :rules (or (:rules slicing) "open")
                       :field-is-sequential? field-is-sequential?
                       :base-form captured-base-form
                       :base-sch base-sch-for-slicing
                       :slices []})
            (update :shape shape/mark-sliced effective-k)))
      res)))

(defn apply-element-patch [{:keys [sch shape] :as old-acc} _id k attr-type {attr-min :min slice-name :sliceName :as main-attr} sub-elements main-path]
  (let [effective-k (if slice-name (keyword (str/replace slice-name "[x]" "X")) k)
        base-field-kw (when slice-name
                        (let [kn (name k)]
                          (when-let [idx (str/index-of kn ":")]
                            (keyword (subs kn 0 idx)))))
        ;; Use shape for field existence check, fall back to mu/get for the actual schema
        field-info (or (shape/get-field shape effective-k)
                       (shape/get-field shape k)
                       (when base-field-kw (shape/get-field shape base-field-kw)))
        sub-sch (mu/get sch effective-k)
        base-sch (or sub-sch (mu/get sch k) (when base-field-kw (mu/get sch base-field-kw)))
        min-val (when attr-min (parse-long (str attr-min)))
        ;; Choice type variants (medication[x] → medicationCodeableConcept, medicationReference)
        ;; are individually optional — the min constraint applies to the group, not each variant
        choice-type? (and _id (str/includes? (str _id) "[x]"))
        props (cond-> (merge (select-keys main-attr [:isSummary :short :definition :comment :binding])
                             (representation-props main-attr))
                choice-type? (assoc :optional true)
                ;; The shape records only the definition's own top-level fields,
                ;; so below that level an existing child is known by sub-sch.
                ;; Without it a nested min 1 (AssignedEntity.addr 1..*) was dropped.
                (and (not choice-type?) min-val (or field-info sub-sch (zero? min-val))) (assoc :optional (zero? min-val)))]
    (if slice-name
      (let [inherited (inherited-slice-site old-acc base-field-kw main-path slice-name)
            ctx (prepare-slice-context old-acc k attr-type main-attr sub-elements main-path
                                       (or (:base-sch inherited) base-sch) min-val props slice-name)]
        (cond
          (:is-extension? ctx) (apply-extension-slice old-acc ctx)
          inherited (apply-inherited-slice old-acc inherited sub-elements main-path slice-name ctx)
          :else (apply-non-extension-slice old-acc base-sch sub-elements main-path slice-name ctx)))
      (apply-regular-element old-acc effective-k attr-type main-attr props sub-elements main-path sub-sch field-info))))

;; ---------------------------------------------------------------------------
;; Extension classification
;; ---------------------------------------------------------------------------

(defn simple-extension? [{:keys [type differential url]}]
  (and (= type "Extension")
       (not= url "http://hl7.org/fhir/StructureDefinition/Extension")
       (let [elements (:element differential)
             value-element (first (filter #(-> % :path (= "Extension.value[x]")) elements))
             complex-extensions (filter #(and (-> % :path (= "Extension.extension"))
                                              (not= "0" (str (:max %))))
                                        elements)]
         (and value-element
              (not= "0" (str (:max value-element)))
              (empty? complex-extensions)))))

;; ---------------------------------------------------------------------------
;; element-definition->attribute
;; ---------------------------------------------------------------------------

(defn element-definition->attribute [acc parent-path items]
  (let [parent-path-count (count parent-path)
        attrs (into [] (filter (fn [{:keys [path]}]
                                 (= (- (count path) parent-path-count) 1)))
                    items)
        ;; A differential may constrain a grandchild without restating the level
        ;; in between (ReferralNote gives ClinicalDocument.component.structuredBody
        ;; but never ClinicalDocument.component). Synthesize the missing level from
        ;; the shared prefix, otherwise the whole subtree is dropped.
        attrs (if (seq attrs)
                attrs
                (when-let [p (some #(let [p (:path %)]
                                      (when (> (count p) parent-path-count) p))
                                   items)]
                  [{:path (into [] (take (inc parent-path-count)) p)}]))]
    (if (empty? attrs)
      acc
      (let [{attr-types :type
             main-path  :path
             :as        main-attr} (apply merge attrs)
            sub-elements (into [] (filter (fn [{:keys [path]}]
                                            (>= (count path) parent-path-count)))
                               items)
            id (nth main-path parent-path-count)
            expand? (str/includes? id "[x]")
            declared (if (nil? attr-types)
                       (if (:contentReference main-attr)
                         [nil]
                         [{:code nil}])
                       attr-types)
            concrete (filterv :code declared)
            ;; A choice element gets one key per declared type, so folding the
            ;; whole list builds the choice. An element with no `[x]` that
            ;; declares several types is not that: it is ONE polymorphic slot
            ;; whose instances name their type in `xsi:type`. Folding it patched
            ;; the same key once per type and left whichever the package listed
            ;; last, so fold once over a synthetic type carrying the whole list
            ;; and let compute-element-patch emit the choice for it.
            passes (if (and (not expand?)
                            (nil? (:sliceName main-attr))
                            (> (count concrete) 1))
                     [(assoc (first concrete) ::type-union concrete)]
                     declared)]
        (reduce
         (fn [acc {:keys [code] :as attr-type}]
           (if (or (not expand?) code)
             (apply-element-patch acc id
                                  (if expand?
                                    (keyword (str/replace id "[x]"
                                                          (str (str/upper-case (subs code 0 1)) (subs code 1))))
                                    (keyword id))
                                  attr-type main-attr sub-elements main-path)
             acc))
         acc
         passes)))))

;; ---------------------------------------------------------------------------
;; Structure definition properties
;; ---------------------------------------------------------------------------

(defn- choice-variant-kw
  "value[x] + type code -> :valueQuantity, matching element-definition->attribute."
  [leaf code]
  (keyword (str/replace leaf "[x]" (str (str/upper-case (subs code 0 1)) (subs code 1)))))

(defn snapshot->element-order
  "Map each complex path in an SD snapshot to its child element keys in document
   order. Choice elements expand to one key per declared type; slices collapse
   onto the base element name, because XML has no slice concept and every slice
   of an element serializes under that element's name."
  [snapshot-elements]
  (reduce
   (fn [acc {:keys [path type]}]
     (let [segs (str/split path #"\.")]
       (if (< (count segs) 2)
         acc
         (let [parent (str/join "." (butlast segs))
               leaf   (last segs)
               ks     (if (str/includes? leaf "[x]")
                        (into [] (comp (keep :code) (map #(choice-variant-kw leaf %))) type)
                        [(keyword leaf)])]
           (update acc parent (fn [prev] (into (or prev []) (remove (set prev)) ks)))))))
   {}
   snapshot-elements))

(defn snapshot->element-min
  "Each snapshot element's id, split into path segments, mapped to its `min`.

   Keyed on `:id` and not `:path` because `structure-definition->patch` splits
   the id when it builds the walk's path vector: a slice is visible only there,
   as a `component:allergies` segment, and `:path` drops it -- so keying on
   `:path` would collide a slice arm with its unsliced base element, which do
   not share a cardinality."
  [snapshot-elements]
  (into {}
        (keep (fn [{:keys [id path] mn :min}]
                (when-some [k (or id path)]
                  (when-some [m (some-> mn str parse-long)]
                    [(into [] (str/split k #"\.")) m]))))
        snapshot-elements))

(defn snapshot->element-max
  "The `max` counterpart of `snapshot->element-min`, keyed the same way and
   holding the FHIR string (\"1\", \"*\")."
  [snapshot-elements]
  (into {}
        (keep (fn [{:keys [id path] mx :max}]
                (when-some [k (or id path)]
                  (when-some [m (some-> mx str)]
                    [(into [] (str/split k #"\.")) m]))))
        snapshot-elements))

(defn- build-sd-properties
  "Build the properties map for a StructureDefinition. For a complex extension
   (type \"Extension\") the canonical :url and :fhir/value-key :complex are stamped so
   the schema carries enough to fold/unfold the extension without an external
   url->value-type registry (simple extensions get :fhir/value-key :valueX instead).
   Non-extension StructureDefinitions (profiles, resources) are unaffected."
  [{:keys [description title url snapshot] t :type} base-element]
  (let [extension? (= t "Extension")
        ;; Resources and datatypes name their root path in :type, so the order
        ;; table answers to it directly. Logical models do not: a CDA SD sets
        ;; :type to the canonical URL while its snapshot paths are rooted at the
        ;; id, and looking up the URL silently yields no order at all.
        order      (or (get *element-order* t)
                       (get *element-order* (-> snapshot :element first :path)))]
    (-> {:closed true}
        (cond->
          t           (assoc :resourceType t)
          (seq order) (assoc :fhir/element-order order)
          description (assoc :fhir.structure-definition/description description)
          title       (assoc :fhir.structure-definition/title title)
          (and extension? url) (assoc :url url)
          extension?  (assoc :fhir/value-key :complex))
        (cond->
          (:definition base-element) (assoc :fhir/definition (:definition base-element))
          (:short base-element) (assoc :fhir/short (:short base-element))))))

(defn structure-definition->patch [{{:keys [element]} :differential t :type
                                    :as x}]
  (let [base-element (first (filter #(-> % :id (= t)) element))
        ;; In complex extensions, the :extension field should be optional because
        ;; named slices are promoted to map keys — the unsliced :extension array
        ;; only holds remainders.
        force-extension-optional? (= t "Extension")]
    (fn [acc]
      (let [sd-props (build-sd-properties x base-element)
            props-handled (-> acc
                              (update :form conj `(~'mu/update-properties ~'merge ~sd-props)))]
        ;; Group elements by their first 2 path segments, then sort so base
        ;; fields (no `:` in key) come before their slices (with `:`). This is
        ;; needed because xforms/by-key can emit groups in hash-map order.
        (let [groups (into []
                          (comp
                           (remove #(-> % :id (= t)))
                           (map (fn [x]
                                  (assoc x :path (into [] (str/split (or (:id x) (:path x)) #"\.")))))
                           (map (fn [x]
                                  (if (and force-extension-optional?
                                           (= (:path x) [t "extension"])
                                           (not (:sliceName x)))
                                    (assoc x :min 0)
                                    x)))
                           (xforms/by-key (fn [{:keys [path]}]
                                            (into [] (take 2) path))
                                          (xforms/into [])))
                          element)
              sorted (sort-by (fn [[k _]]
                                (let [seg (second k)
                                      base (when seg
                                             (let [idx (str/index-of seg ":")]
                                               (if idx (subs seg 0 idx) seg)))
                                      has-colon? (and seg (str/includes? seg ":"))]
                                  [base (if has-colon? 1 0)]))
                              groups)]
          (flush-pending-slicing
           (reduce (fn [acc [_k items]]
                     (element-definition->attribute acc [t] items))
                   props-handled
                   sorted)))))))

(defn sch-form [acc]
  (assoc acc :form `(~'-> (~'m/schema :map ~'options) ~@(:form acc))))

(defn- add-local-registry-refs-to-acc
  "Assoc local-registry entries onto acc, adding source-kws to :references."
  [acc entries]
  (let [ref-kws (into #{}
                      (keep (fn [[_ {:keys [type source-kw source-ref]}]]
                              (cond
                                (= :ref type) source-kw
                                ;; :own entries that chain from a base def need the
                                ;; base's namespace in :references for :require generation.
                                source-ref source-ref)))
                      entries)]
    (-> acc
        (assoc :local-registry entries)
        (update :references into ref-kws))))

(defn- lr-key->def-name
  "Convert a local-registry key like \"#Bundle.link\" to a def name like \"Bundle-link\"."
  [lr-key]
  (str/replace lr-key #"[#.]" {"#" "" "." "-"}))

(defn wrap-local-registry
  ([acc] (wrap-local-registry acc nil))
  ([acc base-kw]
   (if-some [local-registry (not-empty @*local-registry*)]
     (let [base-lr (:local-registry acc)
           entries (into {}
                        (map (fn [[k {:keys [form forms sch]}]]
                               (let [into-schema-form (make-into-schema-form form)
                                     base-entry (get base-lr k)]
                                 (if-let [source-kw
                                          (when base-entry
                                            (let [src (case (:type base-entry)
                                                        :own base-kw
                                                        :ref (:source-kw base-entry))
                                                  src-lr (:local-registry (get @*schema-atom* src))
                                                  src-form (:form (get src-lr k))]
                                              (when (= into-schema-form src-form)
                                                src)))]
                                   [k {:type :ref :source-kw source-kw}]
                                   ;; When this entry differs from its base and a base entry exists,
                                   ;; wrap the patch forms in a pipeline that chains from the base's def.
                                   (if (and base-entry (seq (or forms [form])))
                                     (let [src (case (:type base-entry)
                                                 :own base-kw
                                                 :ref (:source-kw base-entry))
                                           base-def-sym (symbol (str (kw->ns-sym src))
                                                                (lr-key->def-name k))
                                           all-forms (or forms [form])
                                           wrapped `(~'-> (~'m/schema ~base-def-sym ~'options)
                                                          ~'m/deref
                                                          ~@all-forms)]
                                       [k {:type :own :form (make-into-schema-form wrapped) :sch sch
                                           :source-ref src}])
                                     [k {:type :own :form into-schema-form :sch sch}])))))
                        local-registry)]
       (add-local-registry-refs-to-acc acc entries))
     ;; No new local-registry entries from processing, but the acc may have
     ;; inherited entries from the base. Convert :own entries to :ref.
     (if (and base-kw (:local-registry acc))
       (let [refs (into {}
                        (map (fn [[k entry]]
                               [k (case (:type entry)
                                    :ref entry
                                    :own {:type :ref :source-kw base-kw})]))
                        (:local-registry acc))]
         (add-local-registry-refs-to-acc acc refs))
       acc))))

;; ---------------------------------------------------------------------------
;; Simple extension patch
;; ---------------------------------------------------------------------------

(defn- simple-extension->patch [{:keys [name title description url]
                                 {:keys [element]} :differential}]
  (let [value-element (first (filter #(-> % :path (= "Extension.value[x]")) element))
        attr-types (:type value-element)
        attr-type (if (seq attr-types) (first attr-types) {:code "Element"})
        id (:id value-element)
        main-path (into [] (str/split (or id (:path value-element)) #"\."))
        ;; Value key (:valueString / :valueReference / ...) derived from the single
        ;; value[x] type code, so the extension schema carries enough to fold/unfold a
        ;; FHIR extension entry without an external url->value-type registry. Only set
        ;; when the value[x] has a concrete type (skip the {:code "Element"} fallback).
        value-key (when-let [c (and (seq attr-types) (:code attr-type))]
                    (keyword (str "value" (str/upper-case (subs c 0 1)) (subs c 1))))]
    (fn [_acc]
      (let [{new-sub-sch :sch new-sub-form :form primitive? :primitive?}
            (attr->value-schema-patch {:sch nil, :form [], :new-field? true}
                                      id attr-type value-element [] main-path)

            props (cond-> {:closed true
                           :resourceType name}
                    description (assoc :fhir.structure-definition/description description)
                    title (assoc :fhir.structure-definition/title title)
                    url (assoc :url url)
                    value-key (assoc :fhir/value-key value-key)
                    (:definition value-element) (assoc :fhir/definition (:definition value-element))
                    (:short value-element) (assoc :fhir/short (:short value-element))
                    primitive? (assoc :fhir/primitive-extension true)
                    (:binding value-element) (assoc :binding (:binding value-element)))

            final-sch (-> (or new-sub-sch [:any])
                          (m/schema external-registry)
                          (mu/update-properties (fn [p] (merge p props))))]

        {:sch final-sch
         :form [`(~'-> ~(first new-sub-form) (~'m/schema ~'options) (~'mu/update-properties ~'merge ~props))]}))))

;; ---------------------------------------------------------------------------
;; structure-definition->schema
;; ---------------------------------------------------------------------------

(defn- definition->schema [schema-atom]
  (fn [{:keys [url version fhirVersion kind name type]
        {:keys [element]} :differential baseDefinition :baseDefinition
        :as x}]
    (when (and *compile-slice-counts* (not *rebuild-inherited-slicings*))
      (throw (ex-info "*compile-slice-counts* requires *rebuild-inherited-slicings*: a derived profile would merge an arm into a counted field"
                      {:type ::slice-counts-without-rebuild :definition url})))
    (let [kw (uri->kw2 url version)
          basekw (when baseDefinition
                   (if *canonical-index*
                     (or (resolve-canonical-kw baseDefinition)
                         (unindexed-kw baseDefinition [fhirVersion version]))
                     (let [base-def (strip-canonical-version baseDefinition)
                           base-url ^URL (io/as-url base-def)
                           path (into [] (remove empty?) (str/split (.getPath base-url) #"\/"))
                           m-name (munge-ns (str/replace (last path) "." "-"))]
                       (or (first (filter #(= (kw->type-name %) m-name) (keys @schema-atom)))
                           (uri->kw2 base-def (or fhirVersion version))))))
          ;; Complex extensions should derive from Element (id + extension only)
          ;; instead of Extension (which carries all value[x] variants)
          basekw (if (and basekw
                          (= type "Extension")
                          (not (simple-extension? x))
                          (not= url "http://hl7.org/fhir/StructureDefinition/Extension"))
                   (lookup-schema-kw "Element" (or fhirVersion version))
                   basekw)
          recursive-references (into #{}
                                     (comp (keep :contentReference)
                                           (map (fn [cr]
                                                  (let [idx (str/index-of cr "#")]
                                                    (if idx (subs cr (inc idx)) (subs cr 1)))))
                                           (map #(into [] (str/split % #"\."))))
                                     element)
          local-registry (atom {})
          is-simple? (simple-extension? x)
          ;; Ask the index about the *canonical*, not about the keyword the scan
          ;; happened to choose. Those differ whenever a driver registers aliases:
          ;; the scan can return an alias keyword the index has never heard of,
          ;; and testing that keyword would skip the check exactly where it is
          ;; needed. The canonical is what says whether this run defines the base.
          _ (when (and *defer-unready-base*
                       basekw (not is-simple?)
                       (contains? *canonical-index* (strip-canonical-version baseDefinition))
                       (nil? (resolve-malli-sch basekw)))
              (throw (ex-info (str "base schema not generated yet: " basekw)
                              {:type ::base-not-ready :definition url :base basekw})))]
      (swap! schema-atom assoc kw
             (binding [*references-atom* (atom #{})
                       *local-registry* local-registry
                       *recursive-references* recursive-references
                       *base-refs* (atom {})
                       *slicings* (when *rebuild-inherited-slicings*
                                    (atom (if (and basekw (not is-simple?))
                                            (or (:slicings (get @schema-atom basekw)) {})
                                            {})))
                       *live-base-sch* (when (and *rebuild-inherited-slicings* basekw (not is-simple?))
                                         (delay (resolve-malli-sch basekw)))
                       *element-order* (snapshot->element-order
                                        (get-in x [:snapshot :element]))
                       *element-min* (snapshot->element-min
                                      (get-in x [:snapshot :element]))
                       *element-max* (snapshot->element-max
                                      (get-in x [:snapshot :element]))]
               (cond->
                (if (and basekw (not is-simple?))
                 (do
                   (swap! *references-atom* conj basekw)
                   (let [patched (-> schema-atom deref
                                     (get basekw)
                                     (assoc :sch (resolve-malli-sch basekw))
                                     (assoc :form [])
                                     (update :shape #(or % {}))
                                     ((structure-definition->patch x))
                                     (update :form (fn [f]
                                                     `(~'->
                                                       ~(kw->base-fn-form basekw)
                                                       (~'m/schema ~'options)
                                                       ~'m/deref
                                                       ~@(when (= kind "resource")
                                                           [`(~'mu/assoc :resourceType [:enum ~type])])
                                                       ~@f)))
                                     (assoc :kind kind)
                                     (assoc :references @*references-atom*)
                                     (assoc :base-refs @*base-refs*))]
                     (-> patched
                         (wrap-local-registry basekw))))
                 (let [patch-fn (if is-simple?
                                  (simple-extension->patch x)
                                  (structure-definition->patch x))
                       initial-acc (if is-simple?
                                     {:sch nil :form [] :shape {}}
                                     {:sch  (cond-> (m/schema :map external-registry)
                                              (= kind "resource")
                                              (mu/assoc :resourceType [:enum type]))
                                      :form []
                                      :shape {}})
                       patched-acc (patch-fn initial-acc)]
                   (-> (if is-simple?
                         (assoc patched-acc :form (first (:form patched-acc)))
                         (sch-form patched-acc))
                       (assoc :kind kind)
                       (assoc :references @*references-atom*)
                       (assoc :base-refs @*base-refs*)
                                              wrap-local-registry)))
                 *slicings* (assoc :slicings @*slicings*)))))))

(defn structure-definition->schema
  "A fn that generates one StructureDefinition into `schema-atom`, with the
   definition's own version bound as `*referencing-definition*` for the walk's
   fallbacks."
  [schema-atom]
  (let [process (definition->schema schema-atom)]
    (fn [{:keys [version fhirVersion] :as sd}]
      (binding [*referencing-definition* {:version version :fhirVersion fhirVersion :url (:url sd)}]
        (process sd)))))

;; ---------------------------------------------------------------------------
;; ---------------------------------------------------------------------------

(comment

  ;; New pipeline (see com.breezeehr.fhir-schema-gen/generate!)
  (require '[com.breezeehr.fhir-schema-gen :as gen])
  (def r4b-plan (gen/plan [{:type :bundle :path "definitions.json/profiles-types.json"}
                           {:type :bundle :path "definitions.json/profiles-resources.json"}
                           {:type :bundle :path "definitions.json/extension-definitions.json"}
                           {:type :bundle :path "definitions.json/profiles-others.json"}] #{nil}))
  (def sa (atom {}))
  (gen/generate! sa
                 ["target" "staging" "src"]
                 [".." "fhir" "malli" "r4b" "src"]
                 r4b-plan))
