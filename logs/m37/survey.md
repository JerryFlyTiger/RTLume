# M37 A/B/C 偵察報告（唯讀；工具呼叫約 25 次；沒讀 `product/build/`，沒下載任何東西）

## 先講會改變規格的發現

⚠ 超出指派範圍的發現（2 項）

1. **preflight check 16 會在 kt 還沒改時紅燈，這是設計。**
   - 清單有兩份，要同步改，漏一份不會報錯：
     - `dev/preflight-product.sh:663`：`LICENSE_FILES`，只查 repo 內檔案存在。
     - `dev/preflight-product.sh:745`：`names`，查檔名有沒有出現在 kt 和 stage 腳本的非註解行。
   - 如果只把新檔名加進 `LICENSE_FILES`、沒加進 `names`，preflight 會綠，但沒有任何東西檢查它真的被 stage 和複製。
   - 通過訊息 `dev/preflight-product.sh:764` 寫死「all 5 license files … the 4 slang-server/verible ones」，加檔後數字會變得不準。
2. **mac 端沒有任何腳本檢查 `Contents/license/` 的檔案清單。**
   - 只有 linux 有（`dev/check-linux-tarball.sh:116-119`）。
   - `dev/smoke-ide.sh`、`dev/smoke-ide-linux.sh` 對 `licen` 完全沒有命中，所以不用改。
   - mac 的 RTLume LICENSE 是否進產品，只有 preflight check 16 的靜態比對和人工 `ls` 能驗。

## A. 加 RTLume LICENSE

### `dev/stage-rtlume-bundle.sh`
- 檔頭契約註解 `:15-19` 列出 `licenses/` 下的 4 個檔。新增檔要補一行。
- 實際 stage 在 step 5b（`:262-282`）：
  - `:269-274`：`for name in slang-server-LICENSE.txt … verible-THIRD-PARTY.txt`。
  - `:275-280`：來源是 `$REPO_ROOT/licenses/$name`，檔案不存在或空就 `exit 9`，然後 cp 到 `$DEST/licenses/`。
- 檔案只有放在 `licenses/` 底下，這個迴圈才吃得到。repo 根目錄的 `LICENSE` 不會被帶進去。有兩條路：
  - 把 `LICENSE` 複製成 `licenses/<名稱>`，再加進迴圈。
  - 或迴圈另外從 `$REPO_ROOT/LICENSE` 取。這樣的話 `:262-267` 註解要更新，preflight 的檢查邏輯也要跟著改，因為它預設來源是 `licenses/`。
- `:310-312` 與 `:382` 是 One Dark 的獨立路徑，不相關。

### 其他腳本
| 檔案 | 有沒有檢查 license 清單 | 要不要改 |
|---|---|---|
| `dev/preflight-product.sh` | 有，見上面 `:663`、`:745`、`:764`。check 16 的註解 `:656-662` 也寫「slang-server and verible」，可順手更新 | 要改 |
| `dev/check-linux-tarball.sh` | 有，`:116-119` 的檔名清單（7 個）。`:9-10` 檔頭註解也列了 `license/` | 要改，加一個檔名 |
| `dev/check-linux-tarball.test.sh` | 有，fixture 清單 `:51-52` 和 mutation `:104`、`:120` | 要同步改 `:51-52`，否則新檢查在 ok 模式會紅。可考慮加一個 `no-rtlume-license` 模式 |
| `dev/smoke-ide.sh`、`dev/smoke-ide-linux.sh` | 沒有（grep `licen\|jcef\|credits` 無命中） | 不用改 |
| `dev/build-ide.sh`、`dev/gate.sh` | grep 無 license 命中 | 不用改 |
| `dev/check-plugin-zip.sh` | 只管 `surfer/`。extras 比對（`:141-143`）的範圍是 zip 內 `RTLume/surfer/` | 見下面外掛 zip 一節 |

### 文件
- `licenses/README.md`：
  - 標題與前言（`:1-12`）寫「Third-party license texts bundled into the packaged RTLume.app」，`:10` 寫「Every file below is a verbatim upstream license text」。RTLume 自己的 LICENSE 不是第三方，措辭要調整。
  - 它也沒提 `intellij-community-LICENSE.txt`／`NOTICE.txt`。這兩個是 kt 直接從 clone 複製，不是從 `licenses/` 來。
  - 開頭 note（`:3-5`）已經有「Surfer 不在這裡」的先例，可仿照。
  - 如果新增 CEF 授權檔，來源與日期格式照 `:12-14` 的慣例。
- `product/README.md`：
  - `rg licen` 零命中，整份沒有 license 段落。
  - 最近的是 `:54` 的 stage 步驟，以及 `:120-138` 描述 `copyAdditionalFiles` 複製行為。這兩處要不要補一句由主對話決定。
- 根目錄 `README.md`：
  - `:65` 的表格列「`licenses/` — Third-party license texts bundled into the IDE」。
  - `:120-130` 的 License 段落寫「RTLume is licensed under Apache 2.0 (LICENSE)」，列了 slang-server、verible、One Dark、Surfer、IntelliJ Platform。
  - **沒提 JCEF／Chromium**。加 CEF 授權後要補。
  - `:127-128` 寫「inside the IDE `Contents/license/` … or `license/`」。RTLume 自己的 LICENSE 進去後這句仍然成立。

### 外掛 zip（`plugin/`）
- `plugin/build.gradle.kts` 沒有任何 LICENSE 相關設定（grep 零命中）。`plugin/src/main/resources/META-INF/` 只有 `plugin.xml`、`rtlume-jcef.xml`、`rtlume-testrunner.xml`。
- 所以**外掛 zip 目前沒帶 LICENSE**，產品的 `third-party-plugins/rtlume/` 也沒有。
- 外掛 `build.gradle.kts` 沒有任何 `implementation`／`api` 依賴，只有 `bundledPlugin`／`bundledModule`（`:67-69`）。外掛 `lib/` 底下理論上只有自己的 jar 加 Kotlin 標準庫，沒有第三方 jar。這點未實跑確認。
- 要讓外掛帶 LICENSE 的話，現成範本是 Surfer 的寫法：
  - `plugin/build.gradle.kts:196-212`，`PrepareSandboxTask` 的 `from(...) { into(pluginName.map { "$it/surfer" }) }`。
  - 限定在 `prepareSandbox` 與 `prepareSandbox_runIde`（`:201`）。
  - 同樣寫法可以 `from(LICENSE) { into(pluginName) }`。
- 如果走外掛路線，`dev/check-plugin-zip.sh` 的 extras 檢查只比對 `surfer/` 子樹（`:141-143`），不會因為 zip 根多一個 LICENSE 而失敗。`check-plugin-zip.test.sh` 的 fixture 不需要因此改。
- 外掛路線與 `licenses/` stage 路線是兩條獨立路徑，可以只選一條。外掛路線的好處是 JetBrains Marketplace 或單獨分發的 zip 也帶授權檔。放哪條是 architect／主對話的決定。

### 檔名與 NOTICE
- 目前 `licenses/` 的命名慣例是 `<元件>-LICENSE.txt`、`<元件>-THIRD-PARTY.txt`。對應建議檔名：`rtlume-LICENSE.txt`。
- repo 根目錄沒有 `NOTICE`、`NOTICE.txt`。根目錄只有 `LICENSE`（Apache-2.0，`LICENSE:1-2`），所以沒有 NOTICE 需要一起帶。
- 順帶一提：Apache-2.0 §4(d) 只在上游有 NOTICE 時才要求保留。RTLume 無 NOTICE，不涉及。

## B. CEF／Chromium

### jcef-plugin 怎麼打包（clone：`~/Developer/intellij-community`）
- `platform/build-scripts/src/org/jetbrains/intellij/build/CommunityRepositoryModules.kt:260`：`allJcefPlugins()` 納入 bundled plugins。
- `:317-330`：每個 os/arch 一個 `jcefPlugin(os, arch)` layout，加一個空的 cross-platform layout（`:332-336`）。
- `:338-381`：`jcefPlugin(...)` 的 `withGeneratedResources`：
  - 下載 URL：`https://cache-redirector.jetbrains.com/intellij-jbr/jcef-${os.jbrArchiveSuffix}-${arch}-${jcefBuild}.tar.gz`（`:348-352`）。
  - 版本號來自 `build/dependencies/dependencies.properties:6`：`jcefBuild=262-b37`。
  - 解壓後整個移到外掛目錄的 `jcef/`（`:365-375`，`STRIP_ROOT`）。
- `build/dependencies/runtime.properties:2`：`jcef.commit=6658c29eb313b1aca13cc06e4bcd957b96a209e6`，只用在 SBOM（`platform/build-scripts/src/org/jetbrains/intellij/build/impl/sbom/SoftwareBillOfMaterialsImpl.kt:325-341`）。
- 外掛本身的 resources 只有 `plugin.xml`、兩個 icon svg（`plugins/jcef/plugin/resources/META-INF/`），沒有任何 license、credits 檔。
- `plugins/jcef/plugin/plugin-content.yaml`：jar 是 `lib/jcef-plugin.jar`，另有 `lib/modules/intellij.libraries.jcef.jar`，內含 maven 的 `jcef-144.jar`（Java 側綁定）。

### 原生套件有沒有自帶 LICENSE／credits
- **判斷不了，要實機確認。**
- 內容是外部 tarball（`jcef-<os>-<arch>-262-b37.tar.gz`），build scripts 只管下載與解壓，沒有任何程式碼挑選、新增或排除其中的授權檔。
- 這次沒下載（約 300 MB，超出偵察範圍）。
- 建置時不會另外生成 `credits.html`。`about:credits` 是 Chromium 執行期頁面，其資源是否存在要看 tarball 內容。
- 已知的一手事實：RTLume 於 M35 看到的 `dist.mac.aarch64/plugins/jcef-plugin/` 有 318 MB（PLAN.md:9044），但沒列檔案清單。

### JetBrains 自己怎麼處理（IDEA Community）
- `platform/build-scripts/licenses/src/CommunityLibraryLicenses.kt:671-673`：
  - `LibraryLicense("JCEF", libraryName = "jcef", url = "https://bitbucket.org/chromiumembedded/java-cef").newBsd("…/java-cef/src/master/LICENSE.txt")`。
- 該表輸出成 `license/third-party-libraries.html`／`.json`（`platform/build-scripts/src/org/jetbrains/intellij/build/impl/DistributionJARsBuilder.kt:752-770`）。
- 表格只存「名稱、URL、授權類型、授權文字連結」，**沒有 CEF／Chromium 全文**。
- 沒有任何地方列 Chromium 或 CEF（native）本身。`rg -i "chromium|cef"` 在 licenses 目錄只命中 JCEF 這一條 java-cef 條目。
- `license/` 目錄來源：`platform/build-scripts/src/org/jetbrains/intellij/build/impl/BuildTasksImpl.kt:222-224` 把 clone 的 `license/` 整個複製進去。clone 的 `license/` 裡只有 4 個檔：`javahelp_license.txt`、`javolution_license.txt`、`saxon-conditions.html`、`yourkit-license-redist.txt`，沒有 CEF。
- clone 的 `NOTICE.txt`、`LICENSE.txt` 對 `jcef|chromium` 零命中。

### 判斷與信心
- **RTLume 與上游一致（只列在 third-party-libraries）在「對齊 IDEA Community」的意義上是可行的。信心：中高（約 75%）。**
  - 依據：JetBrains 每個 IDE 都這樣出貨。
  - 限制：我沒有實機看過 tarball，不能排除上游 IDE 裡 `jcef/` 目錄已帶 CEF 的 LICENSE。
- **反向的考量（事實，不是方案比較）：**
  - CEF／java-cef 是 BSD-3-Clause。第 2 條要求二進位散布時在文件或隨附材料中重述版權聲明與條款。
  - `third-party-libraries.json` 的 JCEF 列只有連結，未必滿足這條。
  - 這是上游 JetBrains 的做法，風險由它們承擔；RTLume 是下游再散布，同等看待。
  - Chromium 本身帶有幾百個第三方元件的授權，那是 `credits.html` 的內容。
  - 這個判斷不屬於我的範圍，只標示「風險存在」。
- 要判斷「JCEF 原生套件是否自帶授權」，最低成本的做法是實機看 `plugins/jcef-plugin/jcef/` 下有沒有 `LICENSE*`／`credits*`。

## C. 其他隨附元件（只列，不深挖）

| 元件 | 現況 | 錨點 |
|---|---|---|
| JBR（`jbr/`） | 上游表有列「JetBrains Runtime 21，GPLv2+Classpath Exception」。RTLume 的 `license/` 沒有 JBR 專屬檔 | `platform/build-scripts/licenses/src/CommunityLibraryLicenses.kt:703-704`；`dev/check-linux-tarball.sh:86` 只檢查 `jbr/bin/java` 存在 |
| JBR 內建的 `legal/`（OpenJDK 第三方授權） | 未驗證 JBR tarball 是否帶；要實機看 `jbr/legal/` | 推斷，無錨點 |
| JBR API jar | Apache，已在上游表 | `CommunityLibraryLicenses.kt:706-707` |
| 啟動器原生程式 | 上游在 mac／linux 都複製 `license/launcher-third-party-libraries.html`，RTLume 是否繼承是 kt 的事，這裡沒讀 | `platform/build-scripts/src/org/jetbrains/intellij/build/impl/MacDistributionBuilder.kt:297,313`；`…/LinuxDistributionBuilder.kt:453` |
| Surfer 的 Rust 依賴 | 已知缺口，M34 決定延到發佈前 | `PLAN.md:9013` |
| RTLume 外掛 `lib/` 第三方 jar | 外掛 `build.gradle.kts` 沒有實作依賴，推斷只有 Kotlin stdlib 隨 IDE 提供 | `plugin/build.gradle.kts:67-69`（其他行沒讀完整） |
| One Dark 外掛 | 已有 `one-dark-theme-LICENSE.txt`，無缺 | `licenses/one-dark-theme-LICENSE.txt` |

## 還不確定、要實機確認的事
1. `plugins/jcef-plugin/jcef/` 內有沒有 CEF 的 `LICENSE.txt`、`credits.html` 或其他 Chromium 授權檔。**這是 B 項的關鍵未知。**
2. `jbr/legal/`（或 mac 的等價位置）是否存在。
3. `license/launcher-third-party-libraries.html` 在 RTLume 產品是否有被帶上（取決於 kt 的 `copyAdditionalFiles` 與平台預設，我沒讀 `product/build/`）。
4. 外掛 `lib/` 實際內容（zip 實解）。
5. 那份 JCEF 原生 tarball 是否仍可從 `cache-redirector.jetbrains.com/intellij-jbr/jcef-*-262-b37.tar.gz` 取得。我沒發 HEAD／下載，可以不下載整包就確認的做法是 HEAD 看 `Content-Length`。這裡沒做。
6. mac 端 `Contents/license/` 的完整清單：沒有任何自動檢查，只有人工 `ls`。

## 沒讀的範圍
- `product/build/` 全部（依指示）。
- `plugin/build.gradle.kts` 只讀了 `:1-5`、`:109-125`、`:196-215` 與 grep 命中行。
- `dev/preflight-product.sh` 只讀 check 16 附近（`:650-770`）。
- `.github/` 的 workflow 沒讀（grep 無 license 命中）。
- `logs/m37/` 不存在（PLAN.md:9079 說原文要代存此處，目前沒這個目錄）。
