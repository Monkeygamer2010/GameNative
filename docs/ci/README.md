# Fork test build workflow: manual install

`fork-test-build.yml` here is the same file as `.github/workflows/fork-test-build.yml`. It is kept here in case
GitHub refuses a push that touches `.github/workflows/` (an app without the `workflows` permission gets
"refusing to allow a GitHub App to create or update workflow"). Then add it by hand from a phone browser:

1. Open `https://github.com/Monkeygamer2010/GameNative/blob/master/docs/ci/fork-test-build.yml` (or the same path on the
   branch that has it). Tap the **Copy raw file** button (two overlapping squares, top right of the file), or tap **Raw**,
   select all and copy.
2. Go back to the repository's main page, make sure the branch selector shows **master**, then tap **Add file** and
   **Create new file**. (On a narrow screen these may sit under the **...** menu.)
3. In the file name box type `.github/workflows/fork-test-build.yml`. Each `/` turns into a folder.
4. Paste the copied text into the editor.
5. Tap **Commit changes...**, keep **Commit directly to the master branch**, tap **Commit changes**.

Why master: the **Run workflow** button (Actions tab -> **Fork test build**) only appears for workflows on the default
branch, and branches created from master afterwards carry the file, so every push to `claude/**` builds.

Then, to get an APK: push to any `claude/**` branch, or Actions -> **Fork test build** -> **Run workflow** -> pick the branch ->
**Run workflow**. The APK appears under **Releases** (pre-release named `Fork test build <sha> (<branch>)`) after about
30-60 minutes (unverified; first runs are slower while the Gradle cache fills).
