(ns babashka.artifact-test
  (:require [babashka.artifact :as artifact]
            [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.java.shell :refer [sh]]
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
          :sha256 (artifact/sha256 zip)}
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

(deftest directory-test
  (fs/with-temp-dir [tmp {}]
    (let [zip (write-zip (fs/path tmp "lib.zip") {"lib.txt" "hello" "sub/x.txt" "x"})
          art (entry zip linux)
          url (write-manifest (fs/path tmp "a") [art])
          directory #(artifact/directory 'com.example/lib linux)]
      (testing "directory returns the absolute path of the unpacked files"
        (with-manifests tmp [url]
          (fn []
            (let [dir (directory)]
              (is (string? dir))
              (is (fs/absolute? dir))
              (is (= (:sha256 art) (fs/file-name dir)))
              (is (= "hello" (slurp (fs/file dir "lib.txt"))))
              (is (= "x" (slurp (fs/file dir "sub" "x.txt"))))
              (is (= [(:sha256 art)] (cached tmp)))))))
      (testing "directory returns a cached artifact without a download"
        (fs/delete zip)
        (with-manifests tmp [url]
          (fn [] (is (fs/directory? (directory)))))))))

(deftest file-test
  (fs/with-temp-dir [tmp {}]
    (let [file-with (fn [artifact-keys entries & args]
                      (let [zip (write-zip (fs/path tmp "lib.zip") entries)]
                        (with-manifests tmp [(write-manifest (fs/path tmp "a")
                                                             [(entry zip artifact-keys)])]
                          #(apply artifact/file 'com.example/lib args))))
          file (partial file-with nil)]
      (testing "file without a path returns the :file of the manifest entry"
        (let [f (file-with {:file "sub/b.txt"} {"a.txt" "a" "sub/b.txt" "b"})]
          (is (string? f))
          (is (fs/absolute? f))
          (is (= "b" (slurp f)))))
      (testing "a path overrides :file"
        (is (= "a" (slurp (file-with {:file "sub/b.txt"} {"a.txt" "a" "sub/b.txt" "b"} "a.txt")))))
      (testing "file throws on an absent :file"
        (is (thrown-with-msg? ExceptionInfo #"No file c.txt .*Files: a.txt"
                              (file-with {:file "c.txt"} {"a.txt" "a"}))))
      (testing "file with a path returns that file"
        (is (= "b" (slurp (file {"a.txt" "a" "sub/b.txt" "b"} "sub/b.txt")))))
      (testing "file without a path and :file throws and lists the files"
        (is (thrown-with-msg? ExceptionInfo #"No :file in the manifest entry of com.example/lib. Files: a.txt"
                              (file {"a.txt" "a"}))))
      (testing "file throws on an absent path and lists the files"
        (is (thrown-with-msg? ExceptionInfo #"No file c.txt .*Files: a.txt, sub/b.txt"
                              (file {"a.txt" "a" "sub/b.txt" "b"} "c.txt")))
        (is (thrown-with-msg? ExceptionInfo #"No file sub "
                              (file {"a.txt" "a" "sub/b.txt" "b"} "sub")))))))

(deftest executable-test
  (fs/with-temp-dir [tmp {}]
    (let [zip (write-zip (fs/path tmp "lib.zip") {"tool" "#!/bin/sh\necho hello" "a.txt" "a"})]
      (with-manifests tmp [(write-manifest (fs/path tmp "a") [(entry zip nil)])]
        (fn []
          (when-not (fs/windows?)
            (testing "file returns a file from a zip as not executable"
              (is (not (fs/executable? (artifact/file 'com.example/lib "tool")))))
            (testing "executable makes only that file executable"
              (is (= "hello\n" (:out (sh (artifact/executable 'com.example/lib "tool")))))
              (is (not (fs/executable? (artifact/file 'com.example/lib "a.txt"))))))
          (testing "executable throws on an absent path"
            (is (thrown-with-msg? ExceptionInfo #"No file b.txt"
                                  (artifact/executable 'com.example/lib "b.txt")))))))))

(deftest manifest-lookup-test
  (fs/with-temp-dir [tmp {}]
    (let [zip (write-zip (fs/path tmp "lib.zip") {"lib.txt" "hello"})
          a (write-manifest (fs/path tmp "a") [(entry zip linux)])
          b (write-manifest (fs/path tmp "b") [(entry zip linux)])
          c (write-manifest (fs/path tmp "c") [(entry zip nil)])
          lib-directory #(artifact/directory 'com.example/lib linux)]
      (testing "identical manifests do not throw"
        (with-manifests tmp [a b] (fn [] (is (fs/directory? (lib-directory))))))
      (testing "conflicting manifests throw"
        (with-manifests tmp [a c]
          (fn [] (is (thrown-with-msg? ExceptionInfo #"Conflicting manifests" (lib-directory))))))
      (testing "an absent manifest throws"
        (is (thrown-with-msg? ExceptionInfo #"No manifest on the classpath"
                              (artifact/directory 'com.example/absent))))
      (testing "an unqualified symbol throws"
        (is (thrown-with-msg? ExceptionInfo #"Not a qualified symbol"
                              (artifact/directory 'lib)))))))

(deftest sha256-test
  (testing "sha256 returns lower-case hex"
    (fs/with-temp-dir [tmp {}]
      (spit (fs/file tmp "hello.txt") "hello")
      (is (= "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
             (artifact/sha256 (str (fs/path tmp "hello.txt")))))))
  (testing "a manifest on the classpath without :sha256 throws"
    (is (thrown-with-msg? ExceptionInfo #"Missing or invalid :sha256"
                          (artifact/directory 'com.example/unhashed))))
  (fs/with-temp-dir [tmp {}]
    (let [zip (write-zip (fs/path tmp "lib.zip") {"lib.txt" "hello"})
          directory-with (fn [sha]
                         (with-manifests tmp [(write-manifest (fs/path tmp "a")
                                                              [(assoc (entry zip nil) :sha256 sha)])]
                           #(artifact/directory 'com.example/lib)))]
      (testing "a wrong :sha256 throws and leaves the cache empty"
        (is (thrown-with-msg? ExceptionInfo #"Wrong SHA-256"
                              (directory-with (str/join (repeat 64 "0")))))
        (is (empty? (cached tmp))))
      (testing "a :sha256 with a path throws"
        (is (thrown-with-msg? ExceptionInfo #"Missing or invalid :sha256"
                              (directory-with "../../x"))))
      (testing "an upper-case :sha256 matches"
        (is (fs/directory? (directory-with (str/upper-case (artifact/sha256 zip)))))))))

(deftest classpath-url-test
  (fs/with-temp-dir [tmp {}]
    (let [path "META-INF/com.example/bundled/lib.zip"
          url (str "classpath:" path)
          sha (artifact/sha256 (io/file (io/resource path)))
          directory-with (fn [url sha]
                           (with-manifests tmp [(write-manifest (fs/path tmp "a")
                                                                [{:url url :sha256 sha}])]
                             #(artifact/directory 'com.example/lib)))]
      (testing "a wrong :sha256 of a classpath: URL throws with the resolved URL and leaves the cache empty"
        (let [e (try (directory-with url (str/join (repeat 64 "0")))
                     (catch ExceptionInfo e e))
              resolved (str (io/resource path))]
          (is (str/starts-with? (ex-message e)
                                (format "Wrong SHA-256 for %s (%s): expected 0000" url resolved)))
          (is (= {:url url :resolved-url resolved}
                 (select-keys (ex-data e) [:url :resolved-url]))))
        (is (empty? (cached tmp))))
      (testing "an absent classpath: URL throws and leaves the cache empty"
        (is (thrown-with-msg? ExceptionInfo #"No file absent.zip on the classpath for com.example/lib"
                              (directory-with "classpath:absent.zip" sha)))
        (is (empty? (cached tmp))))
      (testing "directory unpacks a classpath: URL to the cache"
        (let [dir (directory-with url sha)]
          (is (= sha (fs/file-name dir)))
          (is (= "hello" (slurp (fs/file dir "lib.txt"))))))
      (testing "directory returns a cached artifact for an absent classpath: URL"
        (is (fs/directory? (directory-with "classpath:absent.zip" sha)))))))

(deftest download-message-test
  (fs/with-temp-dir [tmp {}]
    (let [zip (write-zip (fs/path tmp "lib.zip") {"lib.txt" "hello"})
          {:keys [url] :as art} (entry zip nil)
          err (java.io.StringWriter.)]
      (testing "a download prints [babashka.artifact], the symbol and the URL to *err*"
        (with-manifests tmp [(write-manifest (fs/path tmp "a") [art])]
          #(binding [*err* err] (artifact/directory 'com.example/lib)))
        (is (= (str "[babashka.artifact] Downloading com.example/lib from " url)
               (str/trim (str err))))))))

(deftest zip-entry-test
  (testing "a zip entry outside the target directory throws and leaves the cache empty"
    (fs/with-temp-dir [tmp {}]
      (let [zip (write-zip (fs/path tmp "lib.zip") {"../evil.txt" "evil"})]
        (with-manifests tmp [(write-manifest (fs/path tmp "a") [(entry zip nil)])]
          (fn []
            (is (thrown-with-msg? ExceptionInfo #"Zip entry outside"
                                  (artifact/directory 'com.example/lib)))
            (is (empty? (cached tmp)))))))))

(defn write-tgz [file dir & paths]
  (let [{:keys [exit err]} (apply sh "tar" "-czf" (str file) (concat paths [:dir (fs/file dir)]))]
    (assert (zero? exit) err)
    file))

(defn write-single-entry-tgz [file ^String entry-name ^String content]
  (let [header (byte-array 512)
        put (fn [offset ^String s]
              (System/arraycopy (.getBytes s) 0 header offset (count s)))
        body (byte-array 512)]
    (put 0 entry-name)
    (put 100 "0000644")
    (put 108 "0000000")
    (put 116 "0000000")
    (put 124 (format "%011o" (count content)))
    (put 136 "00000000000")
    (put 148 "        ")
    (put 156 "0")
    (put 257 "ustar")
    (put 263 "00")
    (put 148 (format "%06o" (reduce + header)))
    (aset-byte header 154 0)
    (System/arraycopy (.getBytes content) 0 body 0 (count content))
    (with-open [out (GZIPOutputStream. (io/output-stream (fs/file file)))]
      (.write out header)
      (.write out body)
      (.write out (byte-array 1024)))
    file))

(deftest tar-gz-test
  (fs/with-temp-dir [tmp {}]
    (let [src (fs/create-dirs (fs/path tmp "src" "in"))
          archive-directory (fn [archive]
                            (with-manifests tmp [(write-manifest (fs/path tmp "a")
                                                                 [(entry archive nil)])]
                              #(artifact/directory 'com.example/lib)))]
      (spit (fs/file src "tool") "hello")
      (when-not (fs/windows?)
        (fs/set-posix-file-permissions (fs/path src "tool") "rwxr-xr-x")
        (fs/create-sym-link (fs/path src "link") "tool"))
      (testing "a tar.gz keeps executable files and symlinks"
        (let [dir (archive-directory (write-tgz (fs/path tmp "lib.tar.gz") src "."))]
          (is (= "hello" (slurp (fs/file dir "tool"))))
          (when-not (fs/windows?)
            (is (fs/executable? (fs/path dir "tool")))
            (is (fs/sym-link? (fs/path dir "link")))
            (is (= "hello" (slurp (fs/file dir "link")))))))
      (testing "the tar entry ../../evil.txt writes no file to the cache directory"
        (let [ok (archive-directory (write-single-entry-tgz (fs/path tmp "ok.tar.gz") "ok.txt" "ok"))]
          (is (= "ok" (slurp (fs/file ok "ok.txt")))))
        (try (archive-directory (write-single-entry-tgz (fs/path tmp "evil.tar.gz")
                                                      "../../evil.txt" "evil"))
             (catch ExceptionInfo _))
        (is (empty? (remove #(re-matches #"[0-9a-f]{64}" %) (cached tmp))))))))

(when-not (System/getProperty "babashka.version")
  (deftest jvm-exit-test
    (testing "a JVM exits within 20 seconds after unpacking a tar.gz"
      (fs/with-temp-dir [tmp {}]
        (let [tgz (write-single-entry-tgz (fs/path tmp "lib.tar.gz") "lib.txt" "hello")
              _ (write-manifest (fs/path tmp "a") [(entry tgz nil)])
              classpath (str/join fs/path-separator
                                  [(System/getProperty "java.class.path") (fs/path tmp "a")])
              pb (doto (ProcessBuilder.
                        ^java.util.List
                        [(str (fs/path (System/getProperty "java.home") "bin" "java"))
                         "-cp" classpath "clojure.main" "-e"
                         "(require 'babashka.artifact) (babashka.artifact/directory 'com.example/lib)"])
                   (.redirectErrorStream true)
                   (.redirectOutput (fs/file tmp "out.txt")))
              _ (.put (.environment pb) "BABASHKA_ARTIFACTS_DIR" (str (fs/path tmp "cache")))
              process (.start pb)
              exited? (.waitFor process 20 java.util.concurrent.TimeUnit/SECONDS)]
          (when-not exited?
            (.waitFor (.destroyForcibly process)))
          (is exited?)
          (is (= [(artifact/sha256 tgz)] (cached tmp)) (slurp (fs/file tmp "out.txt"))))))))

(deftest archive-format-test
  (fs/with-temp-dir [tmp {}]
    (let [archive-directory (fn [archive]
                            (with-manifests tmp [(write-manifest (fs/path tmp "a")
                                                                 [(entry archive nil)])]
                              #(artifact/directory 'com.example/lib)))]
      (testing "a text file throws and leaves the cache empty"
        (let [txt (fs/path tmp "lib.txt")]
          (spit (fs/file txt) "x")
          (is (thrown-with-msg? ExceptionInfo #"Not a zip or tar.gz file: .*lib.txt"
                                (archive-directory txt)))
          (is (empty? (cached tmp)))))
      (testing "a gzip file without a tar archive throws and leaves the cache empty"
        (let [gz (fs/path tmp "lib.gz")]
          (with-open [out (GZIPOutputStream. (io/output-stream (fs/file gz)))]
            (.write out (.getBytes "hello")))
          (is (thrown-with-msg? ExceptionInfo #"tar failed" (archive-directory gz)))
          (is (empty? (cached tmp))))))))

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
