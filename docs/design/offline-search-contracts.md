# 离线检索：独立模块需求与字段

上层设计见[离线能力组合与手机工具](offline-phone-tools.md)。

对应[需求和证据](offline-multimodal-search.md)。本次只交付独立 Kotlin 能力与简单单测，不注册系统组件、不接 Agent、UI 或后台任务。以下为逻辑接口，Android 上下文、数据库和回调由调用者显式提供。

**无状态**：仅 M01、M02 推理可持有加载的模型。其他调用不依赖上次调用、全局缓存、单例连接或内存记录。M03、M09 使用调用方指定的私有数据库保存业务数据；M02 修正传入原结果和当前结果，返回新值，由调用方持有。流式操作结束、失败或取消均释放资源，返回的流由接收者关闭。

`?` 可空，`[]` 列表；时间 Long 为 Unix 毫秒，媒体位置 Long 为相对毫秒，区间左闭右开。URI 仅限本地授权资源。无权限、无记录、参数错误、解码失败、模型不可用应可区分。每模块至少一个成功和一个常见失败用例，真机能力不以单测代替。

## M01 全模态向量

- `load / unload / isLoaded / getModelInfo / embedText / embedImage / embedAudio`。本地 CPU 推理，配置 `modelPath:String, dimensions:Int?, threads:Int?, normalize:Boolean`。输入为字符串、图片或 PCM。超限或不支持的配置明确失败。
- 图片 `data:ByteArray, mimeType:String, rotationDegrees:Int`；音频 `data:ByteArray, sampleRate:Int, channels:Int, encoding:String`。
- 结果 `vector:FloatArray, dimensions:Int, modelId:String, modelVersion:String, spaceId:String, normalized:Boolean, elapsedMs:Long`。模型信息另有 `modalities:String[], supportedDimensions:Int[], maxTextTokens:Int?, maxAudioDurationMs:Long?, backend:String, fileSize:Long`。空间标识区分模型版本及影响可比性的配置。

## M02 表情包识别与修正

- `load / unload / isLoaded / getModelInfo / recognize`。配置 `modelPath:String, threads:Int?, maxOutputTokens:Int?`，输入同 M01 图片。选项 `language:String, extractText/describeImage/analyzeEmotion/analyzeMeaning/generateTags:Boolean`。模型信息 `modelId, version, backend:String, fileSize:Long, capabilities:String[]`。
- 结果 `id:String, sourceRef:String?, isMeme:Boolean?, visibleText/description/tone/meaning:String?, subjects/actions/emotions/tags/usage/aliases:String[], uncertain:Boolean, elapsedMs:Long, revision:Long, modifiedBy:String, modifiedAt:Long, corrected:Boolean, reason:String?`。
- `updateResult / addTags / removeTags / resetResult`：Agent 或用户传入当前值、作者、时间和补丁。可修正判断、配文、描述、语气、含义、主体、动作、情绪、标签、场景和别名；省略不改，显式空值可清除可空字段。版本递增，恢复需传同 ID 原值。获取或丢弃结果由持有者完成，不建隐式结果库。

## M03 向量数据库

实现使用 AndroidX `sqlite-bundled` 2.7.1 和 [sqlite-vec 0.1.9](../../third_party/sqlite-vec/README.md)。调用方指定独立的应用私有向量库，不与 M09 的系统 SQLite 连接混用同一文件。每次调用独立加载 APK 内的 `libhermes_vec.so`，沿用原表、小端 Float32 BLOB 与索引，旧库关闭后可直接读取。SQL 先按空间、来源、模态、时间和排除项过滤，再用 `vec_distance_cosine` 算距离，同分按 ID 升序取 Top-K。原生 Float32 运算与 Kotlin Double 基线存在微小舍入差异。未使用近似索引；[设备测试与性能](storage-comparison/README.md)。

- 显式指定数据库，`upsert / upsertBatch / get / search / delete / deleteByFilter / count / getStats / clear`。余弦相似度，拒绝零向量、非有限值和同空间维度冲突。不同空间隔离。
- 记录 `id/spaceId/sourceType/sourceId/modality:String, vector:FloatArray, startMs/endMs/sourceTime:Long?, sourceVersion:String?, createdAt/updatedAt:Long`。只存向量与索引字段。
- 查询 `vector:FloatArray, spaceId:String, topK:Int, minScore:Float?, excludeIds:String[], filter:VectorFilter?`。过滤 `sourceTypes/sourceIds/modalities:String[]?, spaceId:String?, fromTime/toTime:Long?`。
- 命中 `id/sourceType/sourceId/modality:String, score:Float, startMs/endMs/sourceTime:Long?`，分数降序；统计 `recordCount/sourceCount/storageBytes:Long, spaceIds:String[]`。

## M04 相册

- `getAccessStatus / listAlbums / query / get / open / getThumbnail`。图片和视频分别报告 `full/partial/denied`。相册 `id/name:String, imageCount/videoCount:Long, coverUri:String?`。
- 查询 `types/mimeTypes:String[]?, albumId/cursor:String?, fromTime/toTime/modifiedAfter:Long?, limit:Int, sort:String`。页 `items:MediaItem[], nextCursor:String?, hasMore:Boolean`。
- 媒体 `id/uri/type:String, displayName/mimeType/albumId/albumName/version:String?, width/height/rotationDegrees:Int?, sizeBytes/durationMs/takenAt/addedAt/modifiedAt:Long?`。ID 区分卷；原件返回流，缩略图按指定宽高返回编码图片。

## M05 视频画面

- `getInfo / getFrame / extract`。信息 `durationMs:Long, width/height/rotationDegrees/audioTrackCount:Int, frameRate:Float?, videoCodec:String?, hasAudio:Boolean`。
- 请求 `uri:String, startMs:Long, endMs:Long?, intervalMs:Long, maxFrames:Int?`；单帧用 `positionMs:Long`。选项 `maxWidth/maxHeight/quality:Int?, mimeType:String, keyFrameOnly/applyRotation:Boolean`。
- 逐帧返回 `timestampMs/requestedMs:Long, data:ByteArray, mimeType:String, width/height:Int, isKeyFrame:Boolean?`。实际时间不得用请求时间冒充。

## M06 视频声音

- `listTracks / extract`。音轨 `trackIndex:Int, mimeType:String, language:String?, sampleRate/channels/bitrate:Int?, durationMs:Long?`。
- 请求 `uri:String, trackIndex:Int?, startMs:Long, endMs:Long?, sampleRate:Int=16000, channels:Int=1, encoding:String=PCM_S16LE, chunkDurationMs:Long=30000, overlapMs:Long=0`。重叠小于段长；无音轨明确报错。
- 逐段返回 `index/trackIndex/sampleRate/channels:Int, startMs/endMs/sampleCount:Long, data:ByteArray, encoding:String, isLast:Boolean`，保留尾段，采样点按声道计。

## M07 日历

- `hasPermission / listCalendars / queryEvents / getEvent / getReminders / getAttendees`。日历 `id:Long, displayName:String, accountName/accountType/timeZone:String?, visible:Boolean, color:Int?`。
- 查询 `fromTime/toTime:Long, calendarIds:Long[]?, keyword:String?, includeAllDay/includeCanceled/visibleOnly:Boolean, limit:Int?`。
- 事件和实例共有 `eventId/calendarId:Long, title/description/location/timeZone/status:String?, allDay:Boolean`。事件另有 `startTime:Long, endTime:Long?, duration/recurrenceRule/organizer:String?`，实例另有 `beginTime/endTime:Long`。重复按实例，全天按 UTC 日期。提醒 `minutes:Int, method:String`；参与者 `name/email/relationship/responseStatus:String?`。

## M08 联系人

- `hasPermission / query / get / findByPhone / findByEmail / openPhoto`。查询 `keyword/organization/cursor:String?, hasPhone:Boolean?, starredOnly:Boolean, modifiedAfter:Long?, limit:Int`。分页同 M04。
- 摘要 `id:Long, lookupKey:String, displayName/photoUri:String?, hasPhone/starred:Boolean, updatedAt:Long?`。按 lookupKey 回查。详情 `summary, givenName/familyName/nickname/birthday:String?, notes/websites:String[], phones/emails/organizations/addresses:对象列表`。
- 电话 `number:String, normalizedNumber/label:String?, primary:Boolean`；邮箱 `address:String, label:String?, primary:Boolean`；组织 `company/department/jobTitle:String?`；地址 `formattedAddress/label:String?`。

## M09 通知监听与历史

- `hasAccess / isConnected / getActiveNotifications` 和系统回调转换。连接状态由系统事件或调用者提供。事件 `type:String, notification:NotificationData?, notificationKey:String?, timestamp:Long, removalReason:Int?`，类型 posted/removed/connected/disconnected。
- 通知 `key/packageName:String, notificationId:Int, appName/tag/channelId/category/groupKey/title/text/bigText/subText:String?, textLines:String[], postTime:Long, whenTime:Long?, ongoing/groupSummary:Boolean`。
- `saveOrUpdate / markRemoved / get / query / delete / deleteByFilter / prune / count / getStats / clear`。记录 `recordId:String, notification:NotificationData, firstSeenAt/lastSeenAt/updatedAt:Long, removedAt:Long?, updateCount:Int, state:String`。活动键去重，更新替换，划掉保留，再发布新建。
- 查询 `limit:Int, cursor:String?, sort:String`，分页同 M04。过滤 `packageNames/channelIds/categories/states:String[]?, fromTime/toTime:Long?, keyword:String?, includeOngoing/includeGroupSummary:Boolean`。统计 `recordCount/packageCount/storageBytes:Long, oldestTime/newestTime:Long?`。

## M10 资源有效性

- `validate / validateBatch / exists / canRead / filterValid`。输入 `sourceType/sourceId:String, uri/version:String?, modifiedAt/sizeBytes/startMs/endMs:Long?`。支持图片、视频、音频、日历、联系人、通知、本地文件和文档。外部数据可显式传入查找函数。
- 输出 `sourceType/sourceId/status/suggestedAction:String, exists/changed:Boolean?, readable/valid/retryable:Boolean, checkedAt:Long`。批量保序，单条失败隔离。
- 仅 `VALID` 通过；`DELETED / NOT_FOUND / CHANGED / PERMISSION_DENIED / TRASHED / UNAVAILABLE / INVALID_URI / INVALID_RANGE / UNKNOWN` 全部跳过。无法访问不等于删除。提供可独立测试的候选过滤，按排名继续取至 K 条有效结果或耗尽，不直接操作向量库。
