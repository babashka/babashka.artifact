(ns babashka.artifact
  "Downloads artifacts declared by manifests on the classpath."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io File IOException]
           [java.net URL]
           [java.nio.file Path]
           [java.security MessageDigest]
           [java.util List]
           [java.util.zip GZIPInputStream ZipEntry ZipFile]))

(set! *warn-on-reflection* true)

(def ^:private manifest-prefix "META-INF/babashka/artifacts")

(defn- normalize-os [os-name]
  (let [s (str/lower-case os-name)]
    (cond
      (str/starts-with? s "mac") :macos
      (str/starts-with? s "windows") :windows
      :else (keyword (str/replace s #"\s+" "-")))))

(defn- normalize-arch [os-arch]
  (let [s (str/lower-case os-arch)]
    (case s
      ("amd64" "x86_64") :x86_64
      ("arm64" "aarch64") :aarch64
      (keyword s))))

(defn- detect-libc []
  (let [maps (try (str/join "\n" (fs/read-all-lines "/proc/self/maps"))
                  (catch Exception _ ""))
        lib-match? (fn [pattern]
                     (boolean (some #(and (fs/directory? %) (seq (fs/glob % pattern)))
                                    ["/lib" "/lib64"])))]
    (cond
      (str/includes? maps "ld-musl") :musl
      (str/includes? maps "libc.so.6") :glibc
      (and (lib-match? "ld-musl-*") (not (lib-match? "ld-linux*"))) :musl
      :else :glibc)))

(defn platform
  "Returns the current platform as a map of :os, :arch and, on Linux, :libc.
  :os is :macos, :linux or :windows.
  :arch is :aarch64 or :x86_64.
  :libc is :glibc or :musl.
  Other systems return their own name as a lower-case keyword.
  opts may hold :os, :arch and :libc to override the detected values."
  ([] (platform nil))
  ([opts]
   (let [host-os (normalize-os (System/getProperty "os.name"))
         os (or (:os opts) host-os)
         arch (or (:arch opts) (normalize-arch (System/getProperty "os.arch")))
         libc (or (:libc opts)
                  (when (= :linux os)
                    (if (= :linux host-os) (detect-libc) :glibc)))]
     (cond-> {:os os :arch arch}
       libc (assoc :libc libc)))))

(defn- cache-root []
  (or (some-> (not-empty (System/getenv "BABASHKA_ARTIFACTS_DIR")) fs/absolutize)
      (fs/path (fs/xdg-cache-home "babashka") "artifacts")))

(defn- manifest-path [sym]
  (str manifest-prefix "/" (namespace sym) "/" (name sym) "/manifest.edn"))

(defn- manifest-urls [sym]
  (enumeration-seq
   (.getResources (clojure.lang.RT/baseLoader) (manifest-path sym))))

(defn- read-manifest [sym]
  (when-not (qualified-symbol? sym)
    (throw (ex-info (str "Not a qualified symbol: " (pr-str sym)) {:name sym})))
  (let [urls (distinct (map str (manifest-urls sym)))
        manifests (distinct (map #(edn/read-string (slurp %)) urls))]
    (case (count manifests)
      0 (throw (ex-info (str "No manifest on the classpath at " (manifest-path sym))
                        {:name sym}))
      1 (first manifests)
      (throw (ex-info (str "Conflicting manifests on the classpath for " sym ": "
                           (str/join ", " urls))
                      {:name sym :manifests (vec urls)})))))

(defn- matches? [platform artifact]
  (every? (fn [k] (or (nil? (k artifact)) (= (k platform) (k artifact))))
          [:os :arch :libc]))

(defn- select-artifact [sym manifest platform]
  (or (first (filter #(matches? platform %) (:artifacts manifest)))
      (let [available (mapv #(select-keys % [:os :arch :libc]) (:artifacts manifest))]
        (throw (ex-info (format "No artifact of %s for %s. Available: %s"
                                sym (pr-str platform) (str/join ", " (map pr-str available)))
                        {:name sym :platform platform :available available})))))

(defn- check-artifact [sym {:keys [url resource sha256]}]
  (when (and url resource)
    (throw (ex-info (str "Both :url and :resource in a manifest entry of " sym)
                    {:name sym :url url :resource resource})))
  (when-not (string? (or url resource))
    (throw (ex-info (str "Missing :url or :resource in the manifest of " sym) {:name sym})))
  (when-not (and (string? sha256) (re-matches #"[0-9a-fA-F]{64}" sha256))
    (throw (ex-info (format "Missing or invalid :sha256 for %s: expected 64 hex digits, got %s"
                            (or url resource) (pr-str sha256))
                    (cond-> {:name sym :sha256 sha256}
                      url (assoc :url url)
                      resource (assoc :resource resource))))))

(defn sha256
  "Returns the SHA-256 of file as a lower-case hex string."
  [file]
  (let [digest (MessageDigest/getInstance "SHA-256")
        buf (byte-array 65536)]
    (with-open [in (io/input-stream (fs/file file))]
      (loop []
        (let [n (.read in buf)]
          (when-not (neg? n)
            (.update digest buf 0 n)
            (recur)))))
    (str/join (map #(format "%02x" %) (.digest digest)))))

(defn- archive-format [file]
  (with-open [in (io/input-stream (fs/file file))]
    (let [header (vec (repeatedly 4 #(.read in)))]
      (cond
        (= [0x50 0x4b 0x03 0x04] header) :zip
        (= [0x1f 0x8b] (subvec header 0 2)) :tar.gz))))

(defn- unzip [zip dir]
  (let [^Path root (fs/normalize (fs/absolutize dir))]
    (fs/unzip zip root
              {:extract-fn
               (fn [{entry-name :name}]
                 (or (fs/starts-with? (fs/normalize (fs/path root entry-name)) root)
                     (throw (ex-info (str "Zip entry outside the target directory: " entry-name)
                                     {:entry entry-name}))))})))

(defn- untar [archive dir]
  (let [work-dir (fs/parent archive)]
    (with-open [in (GZIPInputStream. (io/input-stream (fs/file archive)))]
      (io/copy in (fs/file work-dir "artifact.tar")))
    (fs/create-dirs dir)
    (let [^List command ["tar" "-xof" "artifact.tar" "-C" (fs/file-name dir)]
          process (-> (ProcessBuilder. command)
                      (.directory (fs/file work-dir))
                      (.redirectErrorStream true)
                      (.start))
          out (slurp (.getInputStream process))
          exit (.waitFor process)]
      (when-not (zero? exit)
        (throw (ex-info (str "tar failed: " (str/trim out)) {:exit exit :out out}))))))

(defn- resource-url ^URL [sym resource]
  (or (.getResource (clojure.lang.RT/baseLoader) resource)
      (throw (ex-info (format "No resource %s on the classpath for %s" resource sym)
                      {:name sym :resource resource}))))

(defn- artifact-url ^URL [sym {:keys [url resource]}]
  (if resource
    (resource-url sym resource)
    (URL. url)))

(defn- install! [sym {:keys [resource] expected :sha256 :as artifact} dir]
  (fs/create-dirs (fs/parent dir))
  (let [tmp (fs/create-temp-dir {:dir (fs/parent dir) :prefix ".install"})]
    (try
      (let [url (artifact-url sym artifact)
            archive (fs/path tmp "artifact")
            out (fs/path tmp "out")]
        (when-not resource
          (binding [*out* *err*]
            (println (format "Downloading %s from %s" sym url))))
        (with-open [in (.openStream url)]
          (io/copy in (fs/file archive)))
        (let [actual (sha256 archive)]
          (when-not (= (str/lower-case expected) actual)
            (throw (ex-info (format "Wrong SHA-256 for %s: expected %s, got %s" url expected actual)
                            {:name sym :url (str url) :expected expected :actual actual}))))
        (case (archive-format archive)
          :zip (unzip archive out)
          :tar.gz (untar archive out)
          (throw (ex-info (str "Not a zip or tar.gz file: " url) {:name sym :url (str url)})))
        (try
          (fs/move out dir {:atomic-move true})
          (catch IOException e
            (when-not (fs/directory? dir)
              (throw e)))))
      (finally
        (fs/delete-tree tmp)))))

(defn- fetch [sym opts]
  (let [artifact (select-artifact sym (read-manifest sym) (platform opts))
        _ (check-artifact sym artifact)
        dir (fs/path (cache-root) (str/lower-case (:sha256 artifact)))]
    (when-not (fs/directory? dir)
      (install! sym artifact dir))
    {:dir (str dir) :artifact artifact}))

(defn directory
  "Returns the absolute path of the directory with the unpacked artifact of sym as a string.
  sym names a manifest on the classpath.
  Uses the first manifest entry that matches the platform.
  Downloads and unpacks the artifact if it is not in the cache.
  Reads the artifact from the classpath if the entry has a :resource.
  opts may hold :os, :arch and :libc to select another platform.
  Throws if the classpath holds no manifest or conflicting manifests for sym, if
  no entry matches the platform, if the :resource is not on the classpath, if
  the archive does not match :sha256, or if it is not a zip or tar.gz file."
  ([sym] (directory sym nil))
  ([sym opts]
   (:dir (fetch sym opts))))

(defn- relative-files [dir]
  (->> (file-seq (fs/file dir))
       (filter fs/regular-file?)
       (map #(str/replace (str (fs/relativize dir %)) File/separator "/"))
       sort
       vec))

(defn file
  "Returns the absolute path of a file in the unpacked artifact of sym as a string.
  path is relative to the artifact directory.
  If path is absent, uses the :file of the manifest entry.
  Downloads the artifact and accepts opts in the same way as directory.
  Throws if path is not a file in the artifact, or if path and :file are absent."
  ([sym] (file sym nil nil))
  ([sym path] (file sym path nil))
  ([sym path opts]
   (let [{:keys [dir artifact]} (fetch sym opts)
         path (or path (:file artifact))
         throw-files (fn [message]
                       (let [files (relative-files dir)]
                         (throw (ex-info (str message ". Files: " (str/join ", " files))
                                         {:name sym :path path :files files}))))]
     (when-not path
       (throw-files (str "No :file in the manifest entry of " sym)))
     (let [f (fs/file dir path)]
       (if (fs/regular-file? f)
         (str f)
         (throw-files (format "No file %s in the artifact of %s" path sym)))))))

(defn executable
  "Returns the absolute path of an executable file in the unpacked artifact of sym as a string.
  Makes the file executable if it is not.
  Accepts path and opts, and throws, in the same way as file."
  ([sym] (executable sym nil nil))
  ([sym path] (executable sym path nil))
  ([sym path opts]
   (let [f (file sym path opts)
         ^File io-file (fs/file f)]
     (when-not (or (.canExecute io-file) (.setExecutable io-file true))
       (throw (ex-info (str "Cannot make file executable: " f) {:name sym :file f})))
     f)))

(defn- path->symbol [path]
  (when-let [[_ group artifact] (re-matches #"META-INF/babashka/artifacts/([^/]+)/([^/]+)/manifest\.edn"
                                            path)]
    (symbol group artifact)))

(defn- entry-paths [entry]
  (cond
    (fs/directory? entry)
    (map #(str/replace (str (fs/relativize entry %)) File/separator "/")
         (fs/glob entry (str manifest-prefix "/*/*/manifest.edn")))
    (fs/regular-file? entry)
    (with-open [zip (ZipFile. (fs/file entry))]
      (mapv #(.getName ^ZipEntry %) (enumeration-seq (.entries zip))))))

(defn- manifest-symbols [classpath]
  (->> (fs/split-paths classpath)
       (mapcat entry-paths)
       (keep path->symbol)
       distinct))

(defn prepare
  "Downloads the artifact of every manifest on the classpath.
  Returns a map of manifest symbol to the path of the artifact directory.
  opts may hold :os, :arch and :libc to download for another platform."
  {:org.babashka/cli {:coerce {:os :keyword :arch :keyword :libc :keyword}}}
  ([] (prepare nil))
  ([opts]
   (into {}
         (map (fn [sym] [sym (directory sym opts)]))
         (manifest-symbols (System/getProperty "java.class.path")))))
