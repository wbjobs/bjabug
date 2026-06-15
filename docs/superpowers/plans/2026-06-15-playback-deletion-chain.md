# Playback Deletion Chain Unification — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Fix viewing record deletion so that deleting a show (by siteKey+vodId) cascades to all episode records, preventing the detail page from resurrecting old playback progress.

**Architecture:** Add cascade deletion at the DAO level (TrackDao), expose it via `History.deleteShow()` for UI callers and a private `deleteShow()` in `PlaybackProgressWriter` for API callers. Patch all full-clear paths to also clean Track data. No new abstractions — 7 files touched, all changes are additions or targeted edits.

**Tech Stack:** Java 17, Android Room ORM, NanoHTTPD local HTTP API

**Spec:** `docs/superpowers/specs/2026-06-15-playback-deletion-chain-design.md`

**Testing:** This project has zero test infrastructure (no test source sets, no test dependencies). Verification is via `gradlew.bat assembleDebug` (compilation check). Manual runtime verification steps are included at the end.

---

### Task 1: TrackDao — Add `deleteByKeyPrefix` and `deleteAll`

**Files:**
- Modify: `app/src/main/java/com/fongmi/android/tv/db/dao/TrackDao.java`

- [ ] **Step 1: Add two new query methods to TrackDao**

In `TrackDao.java`, add these two methods after the existing `delete(String key)` method (after line 22):

```java
    @Query("DELETE FROM Track WHERE `key` LIKE :keyPrefix || '%'")
    public abstract int deleteByKeyPrefix(String keyPrefix);

    @Query("DELETE FROM Track")
    public abstract int deleteAll();
```

The full file should look like:

```java
package com.fongmi.android.tv.db.dao;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;

import com.fongmi.android.tv.bean.Track;

import java.util.List;

@Dao
public abstract class TrackDao extends BaseDao<Track> {

    @Query("SELECT * FROM Track WHERE `key` = :key")
    public abstract List<Track> find(String key);

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public abstract Long insert(Track item);

    @Query("DELETE FROM Track WHERE `key` = :key")
    public abstract void delete(String key);

    @Query("DELETE FROM Track WHERE `key` LIKE :keyPrefix || '%'")
    public abstract int deleteByKeyPrefix(String keyPrefix);

    @Query("DELETE FROM Track")
    public abstract int deleteAll();
}
```

- [ ] **Step 2: Verify compilation**

Run: `gradlew.bat assembleDebug`
Expected: BUILD SUCCESSFUL

- [ ] **Step 3: Commit**

```bash
git add app/src/main/java/com/fongmi/android/tv/db/dao/TrackDao.java
git commit -m "feat: add deleteByKeyPrefix and deleteAll to TrackDao"
```

---

### Task 2: History.java — Add `deleteShow()` instance method

**Files:**
- Modify: `app/src/main/java/com/fongmi/android/tv/bean/History.java` (after `delete()` method, around line 368)

- [ ] **Step 1: Add `deleteShow()` method to History**

In `History.java`, add the following method after the existing `delete()` method (after line 368):

```java
    public int deleteShow() {
        String[] parts = getKey().split(AppDatabase.SYMBOL);
        if (parts.length < 2) return delete().getKey() != null ? 1 : 0;
        String baseKey = parts[0] + AppDatabase.SYMBOL + parts[1];
        String prefix = baseKey + AppDatabase.SYMBOL;
        int affected = AppDatabase.get().getHistoryDao()
            .deleteByKeyPrefix(VodConfig.getCid(), prefix);
        affected += AppDatabase.get().getTrackDao().deleteByKeyPrefix(prefix);
        return affected;
    }
```

This parses the 3-part key (`siteKey@@@vodId@@@cid`) to extract `siteKey@@@vodId`, then prefix-deletes all matching History records (all episodes of this show) and their Track records.

- [ ] **Step 2: Verify compilation**

Run: `gradlew.bat assembleDebug`
Expected: BUILD SUCCESSFUL

- [ ] **Step 3: Commit**

```bash
git add app/src/main/java/com/fongmi/android/tv/bean/History.java
git commit -m "feat: add History.deleteShow() for cascade episode deletion"
```

---

### Task 3: PlaybackProgressWriter — Fix `deleteInternal` and add `deleteShow`

**Files:**
- Modify: `app/src/main/java/com/fongmi/android/tv/playback/PlaybackProgressWriter.java`

- [ ] **Step 1: Add private `deleteShow` helper method**

In `PlaybackProgressWriter.java`, add this private method after the `deleteInternal` method (after line 148, before `findLocal`):

```java
    private static int deleteShow(int cid, String siteKey, String vodId) {
        String baseKey = siteKey + AppDatabase.SYMBOL + vodId;
        String prefix = baseKey + AppDatabase.SYMBOL;
        int affected = AppDatabase.get().getHistoryDao().deleteByKeyPrefix(cid, prefix);
        affected += AppDatabase.get().getTrackDao().deleteByKeyPrefix(prefix);
        return affected;
    }
```

- [ ] **Step 2: Fix the `scope=all` branch — add Track cleanup**

Replace the existing `scope=all` branch (lines 122-127):

```java
        if (input.isAllScope()) {
            if (!input.confirm) return PlaybackProgressApplyResult.failed(input, "全量清理需要confirm=true");
            affected = dao.delete(cid);
            if (affected > 0) RefreshEvent.history();
            return affected > 0 ? PlaybackProgressApplyResult.deleted(input, "", affected) : PlaybackProgressApplyResult.skipped(input, "", "本地记录不存在");
        }
```

With:

```java
        if (input.isAllScope()) {
            if (!input.confirm) return PlaybackProgressApplyResult.failed(input, "全量清理需要confirm=true");
            affected = dao.delete(cid);
            AppDatabase.get().getTrackDao().deleteAll();
            if (affected > 0) RefreshEvent.history();
            return affected > 0 ? PlaybackProgressApplyResult.deleted(input, "", affected) : PlaybackProgressApplyResult.skipped(input, "", "本地记录不存在");
        }
```

- [ ] **Step 3: Fix the `historyKey` branch — handle 2-part and 3-part keys**

Replace the existing `historyKey` branch (lines 128-132):

```java
        if (!TextUtils.isEmpty(historyKey)) {
            affected = dao.delete(cid, historyKey);
            if (affected > 0) RefreshEvent.history();
            return affected > 0 ? PlaybackProgressApplyResult.deleted(input, historyKey, affected) : PlaybackProgressApplyResult.skipped(input, historyKey, "本地记录不存在");
        }
```

With:

```java
        if (!TextUtils.isEmpty(historyKey)) {
            String[] parts = historyKey.split(AppDatabase.SYMBOL);
            if (parts.length >= 3) {
                affected = dao.delete(cid, historyKey);
                AppDatabase.get().getTrackDao().delete(historyKey);
            } else if (parts.length == 2) {
                affected = deleteShow(cid, parts[0], parts[1]);
            } else {
                return PlaybackProgressApplyResult.failed(input, "historyKey 格式不合法");
            }
            if (affected > 0) RefreshEvent.history();
            return affected > 0 ? PlaybackProgressApplyResult.deleted(input, historyKey, affected) : PlaybackProgressApplyResult.skipped(input, historyKey, "本地记录不存在");
        }
```

- [ ] **Step 4: Fix the `siteKey+vodId` branch — remove redundant exact delete**

Replace the existing `siteKey+vodId` branch (lines 133-138):

```java
        if (!TextUtils.isEmpty(input.siteKey) && !TextUtils.isEmpty(input.vodId)) {
            String baseKey = input.siteKey + AppDatabase.SYMBOL + input.vodId;
            affected = dao.delete(cid, baseKey);
            affected += dao.deleteByKeyPrefix(cid, baseKey + AppDatabase.SYMBOL);
            if (affected > 0) RefreshEvent.history();
            return affected > 0 ? PlaybackProgressApplyResult.deleted(input, baseKey, affected) : PlaybackProgressApplyResult.skipped(input, baseKey, "本地记录不存在");
        }
```

With:

```java
        if (!TextUtils.isEmpty(input.siteKey) && !TextUtils.isEmpty(input.vodId)) {
            String baseKey = input.siteKey + AppDatabase.SYMBOL + input.vodId;
            affected = deleteShow(cid, input.siteKey, input.vodId);
            if (affected > 0) RefreshEvent.history();
            return affected > 0 ? PlaybackProgressApplyResult.deleted(input, baseKey, affected) : PlaybackProgressApplyResult.skipped(input, baseKey, "本地记录不存在");
        }
```

- [ ] **Step 5: Fix the `siteKey+scope=site` branch — add Track cleanup**

Replace the existing `siteKey+scope=site` branch (lines 140-144):

```java
        if (!TextUtils.isEmpty(input.siteKey) && (input.isSiteScope() || input.confirm)) {
            String prefix = input.siteKey + AppDatabase.SYMBOL;
            affected = dao.deleteByKeyPrefix(cid, prefix);
            if (affected > 0) RefreshEvent.history();
            return affected > 0 ? PlaybackProgressApplyResult.deleted(input, prefix, affected) : PlaybackProgressApplyResult.skipped(input, prefix, "本地记录不存在");
        }
```

With:

```java
        if (!TextUtils.isEmpty(input.siteKey) && (input.isSiteScope() || input.confirm)) {
            String prefix = input.siteKey + AppDatabase.SYMBOL;
            affected = dao.deleteByKeyPrefix(cid, prefix);
            AppDatabase.get().getTrackDao().deleteByKeyPrefix(prefix);
            if (affected > 0) RefreshEvent.history();
            return affected > 0 ? PlaybackProgressApplyResult.deleted(input, prefix, affected) : PlaybackProgressApplyResult.skipped(input, prefix, "本地记录不存在");
        }
```

- [ ] **Step 6: Verify compilation**

Run: `gradlew.bat assembleDebug`
Expected: BUILD SUCCESSFUL

- [ ] **Step 7: Commit**

```bash
git add app/src/main/java/com/fongmi/android/tv/playback/PlaybackProgressWriter.java
git commit -m "fix: unify deletion chain in PlaybackProgressWriter with cascade and Track cleanup"
```

---

### Task 4: Mobile UI — `HistoryActivity.onItemDelete` uses `deleteShow`

**Files:**
- Modify: `app/src/mobile/java/com/fongmi/android/tv/ui/activity/HistoryActivity.java` (line 92-96)

- [ ] **Step 1: Update `onItemDelete` to use cascade deletion**

Replace the existing `onItemDelete` method (lines 91-96):

```java
    @Override
    public void onItemDelete(History item) {
        mAdapter.remove(item.delete(), () -> {
            if (mAdapter.getItemCount() == 0) mAdapter.setDelete(false);
        });
    }
```

With:

```java
    @Override
    public void onItemDelete(History item) {
        item.deleteShow();
        RefreshEvent.history();
        mAdapter.remove(item, () -> {
            if (mAdapter.getItemCount() == 0) mAdapter.setDelete(false);
        });
    }
```

Note: `RefreshEvent` is already imported in this file (line 19).

- [ ] **Step 2: Verify compilation**

Run: `gradlew.bat assembleDebug`
Expected: BUILD SUCCESSFUL

- [ ] **Step 3: Commit**

```bash
git add app/src/mobile/java/com/fongmi/android/tv/ui/activity/HistoryActivity.java
git commit -m "fix: mobile HistoryActivity uses deleteShow for cascade episode cleanup"
```

---

### Task 5: Leanback UI — `HomeActivity.onItemDelete` and `clearHistory`

**Files:**
- Modify: `app/src/leanback/java/com/fongmi/android/tv/ui/activity/HomeActivity.java` (lines 490-495, 630-636)

- [ ] **Step 1: Update `onItemDelete` to use cascade deletion**

Replace the existing `onItemDelete` method (lines 630-636):

```java
    @Override
    public void onItemDelete(History item) {
        mHistoryAdapter.remove(item.delete());
        if (mHistoryAdapter.size() > 0) return;
        mAdapter.removeItems(getHistoryIndex(), 1);
        mPresenter.setDelete(false);
    }
```

With:

```java
    @Override
    public void onItemDelete(History item) {
        item.deleteShow();
        RefreshEvent.history();
        mHistoryAdapter.remove(item);
        if (mHistoryAdapter.size() > 0) return;
        mAdapter.removeItems(getHistoryIndex(), 1);
        mPresenter.setDelete(false);
    }
```

Note: `RefreshEvent` is already imported in this file (search for `import com.fongmi.android.tv.event.RefreshEvent`).

- [ ] **Step 2: Update `clearHistory` to add Track cleanup**

Replace the existing `clearHistory` method (lines 490-495):

```java
    private void clearHistory() {
        mAdapter.removeItems(getHistoryIndex(), 1);
        History.delete(VodConfig.getCid());
        mPresenter.setDelete(false);
        mHistoryAdapter.clear();
    }
```

With:

```java
    private void clearHistory() {
        mAdapter.removeItems(getHistoryIndex(), 1);
        History.delete(VodConfig.getCid());
        AppDatabase.get().getTrackDao().deleteAll();
        mPresenter.setDelete(false);
        mHistoryAdapter.clear();
    }
```

Note: `AppDatabase` is already imported in this file (line 42).

- [ ] **Step 3: Verify compilation**

Run: `gradlew.bat assembleDebug`
Expected: BUILD SUCCESSFUL

- [ ] **Step 4: Commit**

```bash
git add app/src/leanback/java/com/fongmi/android/tv/ui/activity/HomeActivity.java
git commit -m "fix: leanback HomeActivity uses deleteShow and adds Track cleanup"
```

---

### Task 6: Mobile HistoryAdapter — `clear()` adds Track cleanup

**Files:**
- Modify: `app/src/mobile/java/com/fongmi/android/tv/ui/adapter/HistoryAdapter.java` (lines 51-56)

- [ ] **Step 1: Update `clear()` to also delete all Track records**

Replace the existing `clear()` method (lines 51-56):

```java
    @Override
    public void clear() {
        super.clear();
        setDelete(false);
        History.delete(VodConfig.getCid());
    }
```

With:

```java
    @Override
    public void clear() {
        super.clear();
        setDelete(false);
        History.delete(VodConfig.getCid());
        AppDatabase.get().getTrackDao().deleteAll();
    }
```

- [ ] **Step 2: Add the `AppDatabase` import**

Add this import after the existing imports (after line 12, alongside `com.fongmi.android.tv.databinding.AdapterVodBinding`):

```java
import com.fongmi.android.tv.db.AppDatabase;
```

- [ ] **Step 3: Verify compilation**

Run: `gradlew.bat assembleDebug`
Expected: BUILD SUCCESSFUL

- [ ] **Step 4: Commit**

```bash
git add app/src/mobile/java/com/fongmi/android/tv/ui/adapter/HistoryAdapter.java
git commit -m "fix: mobile HistoryAdapter clear() also cleans Track records"
```

---

### Task 7: Action.java — LAN sync force delete adds Track cleanup

**Files:**
- Modify: `app/src/main/java/com/fongmi/android/tv/server/process/Action.java` (lines 300-311, 313-327)

- [ ] **Step 1: Update `syncHistory` force delete to add Track cleanup**

In the `syncHistory` method, replace line 305:

```java
            if (force) History.delete(config.getId());
```

With:

```java
            if (force) {
                History.delete(config.getId());
                AppDatabase.get().getTrackDao().deleteAll();
            }
```

- [ ] **Step 2: Update `getCallback` force delete to add Track cleanup**

In the `getCallback` method, replace line 317:

```java
                if (force) History.delete(cid);
```

With:

```java
                if (force) {
                    History.delete(cid);
                    AppDatabase.get().getTrackDao().deleteAll();
                }
```

- [ ] **Step 3: Add the `AppDatabase` import**

Add this import after the existing imports (after `import com.fongmi.android.tv.bean.Vod;` around line 15):

```java
import com.fongmi.android.tv.db.AppDatabase;
```

- [ ] **Step 4: Verify compilation**

Run: `gradlew.bat assembleDebug`
Expected: BUILD SUCCESSFUL

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/fongmi/android/tv/server/process/Action.java
git commit -m "fix: LAN sync force delete also cleans Track records"
```

---

### Task 8: Final Verification

- [ ] **Step 1: Full clean build**

Run: `gradlew.bat clean assembleDebug`
Expected: BUILD SUCCESSFUL with no warnings about the changed files

- [ ] **Step 2: Verify all 7 files were changed**

Run: `git diff --stat HEAD~7`
Expected: These 7 files should show changes:
- `app/src/main/java/com/fongmi/android/tv/db/dao/TrackDao.java`
- `app/src/main/java/com/fongmi/android/tv/bean/History.java`
- `app/src/main/java/com/fongmi/android/tv/playback/PlaybackProgressWriter.java`
- `app/src/mobile/java/com/fongmi/android/tv/ui/activity/HistoryActivity.java`
- `app/src/leanback/java/com/fongmi/android/tv/ui/activity/HomeActivity.java`
- `app/src/mobile/java/com/fongmi/android/tv/ui/adapter/HistoryAdapter.java`
- `app/src/main/java/com/fongmi/android/tv/server/process/Action.java`

- [ ] **Step 3: Manual verification — API single-show delete**

Send a DELETE request to the local API:
```
POST http://<device-ip>:9978/api/playback/progress/delete
Content-Type: application/json

[{"siteKey": "test_site", "vodId": "12345"}]
```
Verify:
- All History records with key starting with `test_site@@@12345@@@` are deleted
- All Track records with key starting with `test_site@@@12345@@@` are deleted
- The history page (if open) refreshes and no longer shows these records
- Opening the detail page for this show does NOT jump back to old progress

- [ ] **Step 4: Manual verification — UI single-item delete**

On the mobile history page or TV home history row:
1. Delete a single history item
2. Verify: all episodes of that show are removed from history
3. Open the detail page for the same show — verify no old progress is restored

- [ ] **Step 5: Manual verification — full clear**

On the mobile history page or TV home:
1. Clear all history
2. Verify: History table is empty for current config
3. Verify: Track table is empty (no orphaned track records)
