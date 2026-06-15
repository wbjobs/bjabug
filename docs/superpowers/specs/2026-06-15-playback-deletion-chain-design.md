# 观影记录删除链统一设计

## 问题描述

管理页按 `siteKey + vodId` 清理观影记录时，分集记录没有被一起删除。历史页看似清空（60 条限制），但详情页续播仍跳回旧进度——残留的分集记录被 `findByName(vodName)` 在 `createHistory` 时捞回。

### 根因分析

1. **`deleteInternal` historyKey 分支**：外部传入 2 段式 key（`siteKey@@@vodId`）时，`dao.delete(cid, historyKey)` 精确匹配不命中任何 3 段式记录，且提前 return，不会 fall through 到 `siteKey+vodId` 级联分支。
2. **`deleteInternal` siteKey+vodId 分支**：`dao.delete(cid, baseKey)` 试图精确删除 2 段式 key，永远空跑（所有记录都是 3 段式 `siteKey@@@vodId@@@cid`）。
3. **UI 层 `History.delete()` 实例方法**：只删精确 key，不级联删除同剧的其他分集记录。
4. **TrackDao 缺少前缀删除**：分集的字幕/音轨选择数据无法批量清理。

### 影响范围

| 入口 | 现状 | 问题 |
|------|------|------|
| HTTP API `/api/playback/progress/delete` | 走 `PlaybackProgressWriter.deleteInternal()` | historyKey 2 段式提前 return；siteKey+vodId 多一次无效精确删除 |
| 手机端 HistoryActivity | 直接调 `History.delete()` 实例方法 | 不级联分集，残留记录被 `findEpisode` 复活 |
| TV 端 HomeActivity | 直接调 `History.delete()` 实例方法 | 同上 |
| 全量清理（两端 UI） | `History.delete(cid)` | 无问题，已按 cid 隔离 |
| LAN 同步 force delete | `History.delete(config.getId())` | 无问题，已按 cid 隔离 |

## 设计方案

### 改动范围

共涉及 7 个文件：

- `PlaybackProgressWriter.java` — 修复 `deleteInternal`，新增 `deleteShow` 私有方法
- `History.java` — 新增 `deleteShow()` 实例方法
- `TrackDao.java` — 新增 `deleteByKeyPrefix()` 和 `deleteAll()` 方法
- `HomeActivity.java` (leanback) — `onItemDelete` 改调 `deleteShow()`，`clearHistory()` 补 Track 清理
- `HistoryActivity.java` (mobile) — `onItemDelete` 改调 `deleteShow()`
- `HistoryAdapter.java` (mobile) — `clear()` 补 Track 清理
- `Action.java` — `syncHistory()` force delete 补 Track 清理

### 1. 修复 `PlaybackProgressWriter.deleteInternal()`

现有 5 条分支精简为 4 条，每条保证 cid 隔离 + 级联正确：

#### scope=all 分支（改动：补 Track 清理）

```java
if (input.isAllScope()) {
    if (!input.confirm) return failed(input, "全量清理需要confirm=true");
    affected = dao.delete(cid);
    AppDatabase.get().getTrackDao().deleteAll(); // 补：Track 全量清理
    if (affected > 0) RefreshEvent.history();
    return ...;
}
```

#### historyKey 分支（修复）

识别 key 段数：

- **3 段式**（`siteKey@@@vodId@@@cid`）→ 精确删除单条 History + 对应 Track
- **2 段式**（`siteKey@@@vodId`）→ 拆出 siteKey/vodId，转 `deleteShow(cid, siteKey, vodId)` 级联删除

```java
if (!TextUtils.isEmpty(historyKey)) {
    String[] parts = historyKey.split(AppDatabase.SYMBOL);
    if (parts.length >= 3) {
        // 3 段式：精确删除单条
        affected = dao.delete(cid, historyKey);
        AppDatabase.get().getTrackDao().delete(historyKey);
    } else if (parts.length == 2) {
        // 2 段式：级联删除整部剧
        affected = deleteShow(cid, parts[0], parts[1]);
    } else {
        return failed(input, "historyKey 格式不合法");
    }
    if (affected > 0) RefreshEvent.history();
    return affected > 0 ? deleted(...) : skipped(..., "本地记录不存在");
}
```

#### siteKey+vodId 分支（修复）

去掉无用的 `dao.delete(cid, baseKey)` 精确删除，直接调 `deleteShow`：

```java
if (!TextUtils.isEmpty(input.siteKey) && !TextUtils.isEmpty(input.vodId)) {
    affected = deleteShow(cid, input.siteKey, input.vodId);
    if (affected > 0) RefreshEvent.history();
    return affected > 0 ? deleted(...) : skipped(..., "本地记录不存在");
}
```

#### siteKey + scope=site 分支（改动：补 Track 清理）

```java
if (!TextUtils.isEmpty(input.siteKey) && (input.isSiteScope() || input.confirm)) {
    String prefix = input.siteKey + AppDatabase.SYMBOL;
    affected = dao.deleteByKeyPrefix(cid, prefix);
    AppDatabase.get().getTrackDao().deleteByKeyPrefix(prefix);
    if (affected > 0) RefreshEvent.history();
    return ...;
}
```

#### 新增私有方法 `deleteShow`

```java
private static int deleteShow(int cid, String siteKey, String vodId) {
    String baseKey = siteKey + AppDatabase.SYMBOL + vodId;
    String prefix = baseKey + AppDatabase.SYMBOL;
    int affected = AppDatabase.get().getHistoryDao().deleteByKeyPrefix(cid, prefix);
    affected += AppDatabase.get().getTrackDao().deleteByKeyPrefix(prefix);
    return affected;
}
```

### 2. `History.java` 新增 `deleteShow()` 实例方法

从当前记录的 key 中解析出 `siteKey@@@vodId`，前缀删除该剧所有分集 + Track 记录：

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

现有 `delete()` 实例方法保留不变，用于"只删这一条分集"的场景。

### 3. `TrackDao.java` 新增两个方法

```java
@Query("DELETE FROM Track WHERE `key` LIKE :keyPrefix || '%'")
int deleteByKeyPrefix(String keyPrefix);

@Query("DELETE FROM Track")
int deleteAll();
```

现有 `delete(String key)` 精确删除保留不变。

### 4. UI 调用点改造

> **行为变化说明**：改造前，UI 单条删除（`item.delete()`）只删当前这一集的记录；改造后（`item.deleteShow()`）会删除该剧所有分集记录。这是有意为之——用户从历史列表删除一部剧时，期望的是"清掉这部剧的所有观看记录"，而非只删一集留其他集。

#### 手机端 `HistoryActivity.onItemDelete()`

```java
public void onItemDelete(History item) {
    int affected = item.deleteShow();
    if (affected > 0) RefreshEvent.history();
    mAdapter.remove(item, () -> {
        if (mAdapter.getItemCount() == 0) mAdapter.setDelete(false);
    });
}
```

#### TV 端 `HomeActivity.onItemDelete()`

```java
public void onItemDelete(History item) {
    int affected = item.deleteShow();
    if (affected > 0) RefreshEvent.history();
    mHistoryAdapter.remove(item);
    if (mHistoryAdapter.size() > 0) return;
    mAdapter.removeItems(getHistoryIndex(), 1);
    mPresenter.setDelete(false);
}
```

#### 全量清理入口（改动：补 Track 清理）

现有全量清理路径只删 History 不删 Track，需要补齐：

- `HomeActivity.clearHistory()` → 在 `History.delete(cid)` 后追加 `TrackDao.deleteAll()`
- `HistoryAdapter.clear()` → 在 `History.delete(cid)` 后追加 `TrackDao.deleteAll()`
- `Action.syncHistory()` force delete → 在 `History.delete(cid)` 后追加 `TrackDao.deleteAll()`

### 5. 详情页 `findEpisode` 复活防护

不加额外防护。级联删除修好后，同 `siteKey+vodId` 下不会有残留记录，`findEpisode` 复活问题自然消失。

跨站同名剧的 `findByName` 匹配是已有设计（跨站续播），不在本次修复范围内。

## 三种入口覆盖验证

| 入口 | 修复后行为 | cid 隔离 |
|------|-----------|---------|
| **单片删除**（UI 单条 / API historyKey / API siteKey+vodId） | 删除该剧所有分集 + Track | `deleteByKeyPrefix(cid, ...)` 按 cid 过滤 |
| **按站点清理**（API siteKey + scope=site） | 删除该站点所有剧的所有分集 + Track | `deleteByKeyPrefix(cid, siteKey@@@)` 按 cid 过滤 |
| **全量清理**（UI 清空 / API scope=all） | 删除该配置下所有记录 + Track | `dao.delete(cid)` 按 cid 过滤 |

## 不在本次范围内

- 跨站续播行为不变
- Webhook 外发不受影响
- 远程同步拉取逻辑不变
- 隐身模式逻辑不变
