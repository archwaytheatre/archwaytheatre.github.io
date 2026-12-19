(ns io.github.archwaytheatre.data.ticketsource
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [io.github.archwaytheatre.data.copy-images :as copy-images]
            [io.github.archwaytheatre.data.plays :as plays])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpResponse HttpResponse$BodyHandlers]
           [java.time Duration LocalDate]
           [java.util.zip GZIPInputStream]
           [org.jsoup Jsoup]
           [org.jsoup.nodes Attributes Document Element]))


(defonce client ^HttpClient (HttpClient/newHttpClient))

(defn ungzip-bytes-to-string [gzipped-byte-array]
  (with-open [reader (-> gzipped-byte-array
                         (io/input-stream)
                         (GZIPInputStream.)
                         (io/reader :encoding "UTF-8"))]
    (slurp reader)))

(defn bytes-to-string [byte-array]
  (with-open [reader (-> byte-array
                         (io/input-stream)
                         (io/reader :encoding "UTF-8"))]
    (slurp reader)))

(def root-url "https://www.ticketsource.com")
(def index-page "/archwaytheatre")

(defn fetch-raw-html ^String [page-url]
  (let [user-agent "ATWebBuilder/1.0 (https://archwaytheatre.co.uk/; arch@archwaytheatre.co.uk)"
        request ^HttpRequest (-> (HttpRequest/newBuilder)
                                 (.uri (URI/create (str root-url page-url)))
                                 (.header "User-Agent" user-agent)
                                 (.header "Accept-Encoding" "gzip")
                                 (.header "Referrer" "https://archwaytheatre.co.uk/")
                                 (.timeout (Duration/ofMinutes 1))
                                 (.build))
        response ^HttpResponse (.send client request (HttpResponse$BodyHandlers/ofByteArray))]
    (println "GET:" page-url)
    (println "HTTP:" (.statusCode response))
    (println (.map (.headers response)))

    (or
      (when-let [encoding (.get (.map (.headers response)) "content-encoding")]
        (when (some #{"gzip"} encoding)
          (-> response
              (.body)
              (ungzip-bytes-to-string))))
      (-> response
          (.body)
          (bytes-to-string)))))

(defn fetch-doc ^Document [page]
  (Jsoup/parse (fetch-raw-html page)))

(defn select-first [element css-selector]
  (first (.select element css-selector)))

(defn extract-data [^Element result-card]
  (let [get-attr (fn [^Element el attr-name]
                   (let [attrs ^Attributes (.attributes el)]
                     (when (.hasKey attrs attr-name)
                       (.get attrs attr-name))))
        get-prop (fn [prop-name]
                   (when-let [el (select-first result-card (str "span[itemprop=\"" prop-name "\"]"))]
                     (or (get-attr el "content")
                         (.text el))))]
    {:event-name (get-prop "name")
     :start-date (get-prop "startDate")
     :end-date (get-prop "endDate")
     :image-url (get-prop "image")
     :location  (-> result-card
                    (select-first "div[class=\"event-location\"]")
                    (select-first "a[itemprop=\"name\"]")
                    .text)
     :link       (or (some-> result-card
                             (select-first "div[class=\"event-btn\"]")
                             (select-first "a[class=\"button\"]")
                             (get-attr "href"))
                     (some-> result-card
                             (select-first "a[class=\"card-link\"]")
                             (get-attr "href")))}))

(def replacements
  {"Hogfather" "Terry Pratchett's Hogfather"})

(def to-ignore
  #{"Archway Gift Card / Membership"})

(defn sanitize-name [x]
  (str/lower-case
    (if-let [r (get replacements x)]
      r
      (-> x
          (str/replace " - " " ")
          (str/replace "," " ")
          (str/replace #"\s+" " ")))))

(defn ingest-from [doc]
  (let [events (map extract-data (.select doc "div[class*=\"result-card\"]"))
        ;known-events (set (map str/lower-case (concat (map :name (plays/get-all-future-productions)) to-ignore)))
        ;unknown-events (remove #(-> % :event-name sanitize-name known-events) events)
        ]
    ;(println known-events)
    ;(println (map #(-> % :event-name sanitize-name) events))
    ;unknown-events
    (remove #(-> % :event-name to-ignore) events)))

(defn get-known-event-codes []
  (->> (plays/get-all-future-productions)
       (map (comp :production-code meta)) (map str/lower-case)
       (concat ["goodnight3011"
                "carolscandlelight1712"
                "csbpcc1412"
                "thedingies1912"
                "wonderland0901"
                "comedycottage3001"
                "zimbabwean3101"
                "educatingrita1802"
                "tciotditnt2503"

                "ahplmata2003" ; will want to delete and add this again, once the poster is updated (date was wrong)

                "ahoft2904" ; already created under different name
                "jackflies0306" ; already created under different name
                "medeaeuripides2105"
                "twwryw1806"
                "idonot1507"
                "twitwwgt0808"
                "ycstr1908"
                "killneighbour2309"
                "accrington2810"
                "christmascarol0212"
                "vocation0909"
                "tellingtales1211"

                "whitesize2111"
                "p0115rapunzel"
                ])
       (set)))

(defn split-name [text regex offset?]
  (when-let [bits (re-matches regex text)]
    (vec (take 3 (concat (if offset? [nil] []) (rest bits) [nil nil nil])))))

(defn make-name [title]
  (if (< (count title) 25)
    [nil title nil]
    (let [clean-title (-> title
                          (str/replace #"(?i)presents[,:;]" "presents")
                          (str/replace #"[:_-]" " ")
                          (str/replace #"\s+" " "))]
      (println 'clean-title clean-title)
      (or
        (split-name clean-title #"(?i)(Dingbats Improv Jam) (.+)" true)
        (split-name clean-title #"(?i)(Dingbats Improv Show) (.+)" true)
        (split-name clean-title #"(?i)(.* presents) (.*)" false)
        (split-name clean-title #"(?i)(.*'s) (.*)" false)
        (split-name clean-title #"(?i)(the .* of) (.*)" false)
        (split-name clean-title #"(?i)(the) (.*)" false)
        [nil title nil]))))

(defonce word->score
  (delay
    (into {}
          (map-indexed (fn [idx line]
                         (let [i (str/index-of line ",")]
                           [(subs line 0 i) idx]))
                       (rest (str/split-lines (slurp "./dev/ngram_freq.csv")))))))

(defn word-frequency-score [word]
  (@word->score (str/lower-case word) Long/MAX_VALUE))

(defn wordify-numbers [word]
  (-> word
      (str/replace "0" "oh")
      (str/replace "1" "one")
      (str/replace "2" "two")
      (str/replace "3" "three")
      (str/replace "4" "four")
      (str/replace "5" "five")
      (str/replace "6" "six")
      (str/replace "7" "seven")
      (str/replace "8" "eight")
      (str/replace "9" "nine")))

(defn sanitize [text]
  (when text
    (str/replace text #"[^ a-zA-Z-]" "")))

(defn make-short-code [[part-1 part-2 part-3] start-date]
  (let [part-1s (sanitize part-1)
        part-2s (sanitize part-2)
        part-3s (sanitize part-3)
        words (str/split (str/join " " [part-1s part-2s part-3s]) #"\s+")
        local-date (LocalDate/parse start-date)
        formatter (if (< 2026 (LocalDate/.getYear local-date)) ; fix date component order for 2027 onwards...
                    #(format "p%02d%02d%s" (LocalDate/.getMonthValue local-date) (LocalDate/.getDayOfMonth local-date) %)
                    #(format "%s%02d%02d" % (LocalDate/.getDayOfMonth local-date) (LocalDate/.getMonthValue local-date)))]
    ; if more than 5 words
    (cond
      (= [part-1 part-2 part-3] [nil "Great Expectations" nil]) (formatter "greatexpectations")
      (= [part-1 part-2 part-3] [nil "Romeo & Juliet" nil]) (formatter "romeoandjuliet")
      (= [part-1 part-2 part-3] [nil "Dear Evan Hansen" nil]) (formatter "dearevanhanson")
      (= [part-1 part-2 part-3] ["The Rise and Fall of" "Little Voice" nil]) (formatter "littlevoice")

      (< 5 (count words))
      (do
        ;(println ">>>>>>>>>>" (pr-str [part-1 part-2 part-3]))
        (formatter (str/lower-case (str/join (map (comp first wordify-numbers) words)))))

      (= "Dingbats Improv Jam" part-2)
      (formatter "improvjam")

      (= "Comedy Cottage" part-2)
      (formatter "comedycottage")

      :else
      (let [word-data (map-indexed (fn [idx [priority word]]
                                     (let [wordified (wordify-numbers word)]
                                       {:position idx
                                        :score    (word-frequency-score word)
                                        :word     wordified
                                        :priority (if (not= word wordified)
                                                    2
                                                    priority)}))
                                   (concat
                                     (when part-1s (map (juxt (constantly 1) identity) (str/split part-1s #"\s+")))
                                     (when part-2s (map (juxt (constantly 0) identity) (str/split part-2s #"\s+")))
                                     (when part-3s (map (juxt (constantly 1) identity) (str/split part-3s #"\s+")))))
            short-names (for [word-count (range (count words))]
                          (->> word-data
                               (sort-by :score >)
                               (sort-by :priority)
                               (take (inc word-count))
                               (sort-by :position)
                               (map :word)
                               (str/join)
                               (str/lower-case)))
            best (first (sort-by (fn [candidate] (abs (- 12 (count candidate)))) short-names))]
        ;(println word-data)
        ;(println ">>>>>>>>>>" (pr-str [part-1 part-2 part-3]))
        (formatter best)))))

(defn un-short-code [short-code]
  (-> short-code
      (str/replace #"[0-9]{4}$" "")
      (str/replace #"^p[0-9]{4}" "")))

(defonce !templates (volatile! []))

(defn reset-templates! []
  (vreset! !templates []))

(def about-pre-amble "Ticket release dates (main house full productions): The date shown is the advance sale date for Gold members, Silver members 24hrs later and then general release date is 48 hrs after the date shown on Box Office.")

(defn create-template-event! [{:keys [event-name location start-date end-date image-url link]} known-event-code?]
  (let [name-parts (make-name event-name)
        short-code (make-short-code name-parts start-date)]
    (when (not (known-event-code? short-code))
      (let [d (fetch-doc link)
            title-div (select-first d "div[class=\"eventTitle\"]")
            title-text (.text title-div)
            about-div (select-first d "div[class=\"eventText\"]")
            about-text (or (some-> about-div
                                   (.wholeText)
                                   (str/replace #"^\s+" ""))
                           "")
            image-div (select-first d "img[class=\"eventBannerMedium\"]")
            image-src (some-> image-div (Element/.attr "src"))
            [part-1 part-2 part-3 :as name-parts] (make-name title-text)
            short-code (make-short-code name-parts start-date)
            template {:kind       "NEW EVENT"
                      :code       short-code
                      :image      image-src
                      :about-data {:name-parts {:part-1 part-1
                                                :part-2 part-2
                                                :part-3 part-3}
                                   :director   nil
                                   :start      start-date
                                   :end        (or end-date start-date)
                                   :exclusions []
                                   :author     nil
                                   :ticketurl  (str root-url link)
                                   :location   (case location
                                                 "The Archway Theatre" "Main House"
                                                 "Archway Studio Theatre" "Studio Theatre"
                                                 "The Archway Theatre")
                                   :about-text about-text}}]

        (when (or (nil? short-code)
                  (= name-parts [nil nil nil]))
          (println ">>>" (pr-str title-text)))

        (when (not (known-event-code? short-code))
          (vswap! !templates conj template))))

    (when (known-event-code? short-code)
      (let [start-year (LocalDate/.getYear (LocalDate/parse start-date))
            play (plays/load-production-data start-year short-code)
            existing-ticketurl (:ticketurl play)
            existing-about-text (:about-text play)]
        (when-not existing-ticketurl
          (println ">>> missing link!!!")
          (let [template {:kind       "NEW LINK"
                          :code       short-code
                          :start      start-date
                          :about-data {:ticketurl (str root-url link)}}]
            (vswap! !templates conj template)))

        (when-not existing-about-text
          (println ">>> missing text!!!")
          (let [d (fetch-doc link)
                about-div (select-first d "div[class=\"eventText\"]")
                about-text (or (some-> about-div
                                       (.wholeText)
                                       (str/replace #"^\s+" ""))
                               "")
                template {:kind       "NEW ABOUT TEXT"
                          :code       short-code
                          :start      start-date
                          :about-data {:about-text (-> about-text
                                                       (str/replace about-pre-amble "")
                                                       (str/replace " " "")
                                                       (str/trim))}}]
            (vswap! !templates conj template)))))))

(defn offer-templates []
  (doseq [[idx template] (map-indexed vector @!templates)]
    (println (str "\n==================> Template " (inc idx) " <=================="))
    (pp/pprint template)))

(defn use-template! [template-number]
  (let [{:keys [kind code image start about-data]} (nth @!templates (dec template-number))]
    (case kind
      "NEW EVENT"
      (let [prod (plays/create-production (un-short-code code) about-data)
            {:keys [production-code production-year]} (meta prod)]
        (copy-images/upload-poster production-code production-year
                                   (or image
                                       (io/file "docs/archway_header.png")))
        (sh/sh "git" "add" (str (plays/prod-dir prod))))

      "NEW LINK"
      (let [start-year (LocalDate/.getYear (LocalDate/parse start))
            prod (plays/load-production-data start-year code)
            prod' (assoc prod :ticketurl (:ticketurl about-data))]
        (plays/save-production-data prod')
        (sh/sh "git" "add" (str (plays/prod-dir prod'))))

      "NEW ABOUT TEXT"
      (let [start-year (LocalDate/.getYear (LocalDate/parse start))
            prod (plays/load-production-data start-year code)
            prod' (assoc prod :about-text (:about-text about-data))]
        (plays/save-production-data prod')
        (sh/sh "git" "add" (str (plays/prod-dir prod')))))))

(defn check-for-new-events []
  (let [index-doc (fetch-doc index-page)
        current-events (ingest-from index-doc)
        known-event-codes (get-known-event-codes)]
    (reset-templates!)
    (doseq [event current-events]
      (create-template-event! event known-event-codes))
    (offer-templates)))

(comment

  ;(def x (fetch-doc index-page))
  ;(def xs (ingest-from x))
  ;(def f (first xs))

  ; TODO: STOP!!! STOP!!! STOP!!! STOP!!! STOP!!! STOP!!! STOP!!! STOP!!! STOP!!! STOP!!! STOP!!! STOP!!! STOP!!!
  ; todo: past production exclusion by default?
  ; TODO: STOP!!! STOP!!! STOP!!! STOP!!! STOP!!! STOP!!! STOP!!! STOP!!! STOP!!! STOP!!! STOP!!! STOP!!! STOP!!!
  (check-for-new-events)
  (use-template! 1)
  (use-template! 2)

  ; TODO:
  ; (use-template-for-external! 1)
  ; (use-template-for-arch-production! 1)
  ; TODO: add to git!

  )
