(ns babashka.artifact-test
  (:require [babashka.artifact :as artifact]
            [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [clojure.lang ExceptionInfo]
           [java.util.zip GZIPOutputStream ZipEntry ZipOutputStream]))

(def linux {:os :linux :arch :x86_64 :libc :glibc})

(defn write-zip [file entries]
  (with-open [zos (ZipOutputStream. (io/output-stream (fs/file file)))]
    (doseq [[entry-name content] entries]
      (.putNextEntry zos (ZipEntry. ^String entry-name))
      (.write zos (.getBytes ^String content))
      (.closeEntry zos)))
  file)

(defn entry [zip platform]
  (merge {:url (str (.toURL (.toURI (fs/file zip))))
          :sha256 (#'artifact/file-sha256 zip)}
         platform))

(defn write-manifest [dir artifacts]
  (let [f (fs/file dir "META-INF/babashka/artifacts/com.example/lib/manifest.edn")]
    (fs/create-dirs (fs/parent f))
    (spit f (pr-str {:artifacts artifacts}))
    (io/as-url f)))

(defn with-manifests [tmp urls f]
  (with-redefs [artifact/cache-root (fn [] (fs/path tmp "cache"))
                artifact/manifest-urls (fn [_] urls)]
    (binding [*err* (java.io.StringWriter.)]
      (f))))

(defn cached [tmp]
  (when (fs/directory? (fs/path tmp "cache"))
    (map fs/file-name (fs/list-dir (fs/path tmp "cache")))))

(deftest normalize-test
  (testing "os.name values map to fixed keywords"
    (is (= [:macos :linux :windows :windows :freebsd]
           (map #'artifact/normalize-os
                ["Mac OS X" "Linux" "Windows 11" "Windows Server 2022" "FreeBSD"]))))
  (testing "os.arch values map to fixed keywords"
    (is (= [:x86_64 :x86_64 :aarch64 :aarch64 :riscv64]
           (map #'artifact/normalize-arch
                ["amd64" "x86_64" "aarch64" "arm64" "riscv64"])))))

(deftest platform-test
  (testing "opts override the detected values"
    (is (= {:os :linux :arch :x86_64 :libc :musl}
           (artifact/platform {:os :linux :arch :x86_64 :libc :musl}))))
  (testing ":libc is absent on macOS"
    (is (= {:os :macos :arch :aarch64}
           (artifact/platform {:os :macos :arch :aarch64})))))

(deftest select-artifact-test
  (let [select #(:url (#'artifact/select-artifact 'com.example/lib {:artifacts %1} %2))]
    (testing "an entry matches on equal :os, :arch and :libc"
      (is (= "b" (select [{:os :macos :url "a"} {:os :linux :arch :x86_64 :url "b"}] linux)))
      (is (= "b" (select [{:os :linux :libc :musl :url "a"} {:os :linux :libc :glibc :url "b"}]
                         linux))))
    (testing "an entry without platform keys matches any platform"
      (is (= "a" (select [{:url "a"}] linux))))
    (testing "the first matching entry wins"
      (is (= "a" (select [{:os :linux :url "a"} {:url "b"}] linux))))
    (testing "no matching entry throws and lists the available platforms"
      (is (thrown-with-msg? ExceptionInfo #"No artifact of com.example/lib for .*Available: .*:mac\b"
                            (select [{:os :mac :url "a"}] linux))))))

(deftest resolve-test
  (fs/with-temp-dir [tmp {}]
    (let [zip (write-zip (fs/path tmp "lib.zip") {"lib.txt" "hello" "sub/x.txt" "x"})
          art (entry zip linux)
          url (write-manifest (fs/path tmp "a") [art])
          resolve-lib #(artifact/resolve 'com.example/lib linux)]
      (testing "resolve unpacks the artifact and returns :dir and :artifact"
        (with-manifests tmp [url]
          (fn []
            (let [{:keys [dir artifact]} (resolve-lib)]
              (is (= art artifact))
              (is (= (:sha256 art) (fs/file-name dir)))
              (is (= "hello" (slurp (fs/file dir "lib.txt"))))
              (is (= "x" (slurp (fs/file dir "sub" "x.txt"))))
              (is (= [(:sha256 art)] (cached tmp)))))))
      (testing "a cached artifact resolves without a download"
        (fs/delete zip)
        (with-manifests tmp [url]
          (fn [] (is (= art (:artifact (resolve-lib))))))))))

(deftest manifest-lookup-test
  (fs/with-temp-dir [tmp {}]
    (let [zip (write-zip (fs/path tmp "lib.zip") {"lib.txt" "hello"})
          a (write-manifest (fs/path tmp "a") [(entry zip linux)])
          b (write-manifest (fs/path tmp "b") [(entry zip linux)])
          c (write-manifest (fs/path tmp "c") [(entry zip nil)])
          resolve-lib #(artifact/resolve 'com.example/lib linux)]
      (testing "identical manifests resolve"
        (with-manifests tmp [a b] (fn [] (is (= linux (select-keys (:artifact (resolve-lib)) (keys linux)))))))
      (testing "different manifests throw"
        (with-manifests tmp [a c]
          (fn [] (is (thrown-with-msg? ExceptionInfo #"Different manifests" (resolve-lib))))))
      (testing "an absent manifest throws"
        (is (thrown-with-msg? ExceptionInfo #"No manifest on the classpath"
                              (artifact/resolve 'com.example/absent))))
      (testing "an unqualified symbol throws"
        (is (thrown-with-msg? ExceptionInfo #"Not a qualified symbol"
                              (artifact/resolve 'lib)))))))

(deftest sha256-test
  (testing "a manifest on the classpath without :sha256 throws"
    (is (thrown-with-msg? ExceptionInfo #"Missing or invalid :sha256"
                          (artifact/resolve 'com.example/unhashed))))
  (fs/with-temp-dir [tmp {}]
    (let [zip (write-zip (fs/path tmp "lib.zip") {"lib.txt" "hello"})
          resolve-with (fn [sha]
                         (with-manifests tmp [(write-manifest (fs/path tmp "a")
                                                              [(assoc (entry zip nil) :sha256 sha)])]
                           #(artifact/resolve 'com.example/lib)))]
      (testing "a wrong :sha256 throws and leaves the cache empty"
        (is (thrown-with-msg? ExceptionInfo #"Wrong SHA-256"
                              (resolve-with (str/join (repeat 64 "0")))))
        (is (empty? (cached tmp))))
      (testing "a :sha256 with a path throws"
        (is (thrown-with-msg? ExceptionInfo #"Missing or invalid :sha256"
                              (resolve-with "../../x"))))
      (testing "an upper-case :sha256 resolves"
        (is (:dir (resolve-with (str/upper-case (#'artifact/file-sha256 zip)))))))))

(deftest zip-entry-test
  (testing "a zip entry outside the target directory throws and leaves the cache empty"
    (fs/with-temp-dir [tmp {}]
      (let [zip (write-zip (fs/path tmp "lib.zip") {"../evil.txt" "evil"})]
        (with-manifests tmp [(write-manifest (fs/path tmp "a") [(entry zip nil)])]
          (fn []
            (is (thrown-with-msg? ExceptionInfo #"Zip entry outside"
                                  (artifact/resolve 'com.example/lib)))
            (is (empty? (cached tmp)))))))))

(deftest non-zip-test
  (testing "a download in tar.gz format throws and leaves the cache empty"
    (fs/with-temp-dir [tmp {}]
      (let [tgz (fs/path tmp "lib.tar.gz")]
        (with-open [out (GZIPOutputStream. (io/output-stream (fs/file tgz)))]
          (.write out (.getBytes "hello")))
        (with-manifests tmp [(write-manifest (fs/path tmp "a") [(entry tgz nil)])]
          (fn []
            (is (thrown-with-msg? ExceptionInfo #"Not a zip file: .*lib.tar.gz"
                                  (artifact/resolve 'com.example/lib)))
            (is (empty? (cached tmp)))))))))

(deftest manifest-symbols-test
  (fs/with-temp-dir [tmp {}]
    (write-manifest (fs/path tmp "dir") [])
    (let [jar (write-zip (fs/path tmp "lib.jar")
                         {"META-INF/babashka/artifacts/com.example/jar-lib/manifest.edn" "{}"
                          "META-INF/other.edn" "{}"})]
      (testing "manifest-symbols finds manifests in directories and jars"
        (is (= '[com.example/lib com.example/jar-lib]
               (#'artifact/manifest-symbols
                (str/join fs/path-separator [(fs/path tmp "dir") jar (fs/path tmp "absent")]))))))))
