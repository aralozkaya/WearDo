package org.aralozkaya.weardo.shared.data.db

import org.aralozkaya.weardo.shared.model.CalDavDirectory
import org.aralozkaya.weardo.shared.model.TaskReminder
import org.aralozkaya.weardo.shared.model.TodoTask

fun TaskWithReminders.toDomain(): TodoTask = TodoTask(
    id = task.id,
    uid = task.uid,
    collectionId = task.collectionId,
    summary = task.summary,
    description = task.description,
    status = task.status,
    completedAt = task.completedAt,
    priority = task.priority,
    dtStart = task.dtStart,
    due = task.due,
    percentComplete = task.percentComplete,
    categories = task.categories,
    recurrenceRule = task.recurrenceRule,
    exDates = task.exDates,
    rDates = task.rDates,
    parentUid = task.parentUid,
    reminders = reminders.map { it.toDomain() },
    etag = task.etag,
    syncState = task.syncState,
    updatedAt = task.updatedAt,
    extraProperties = task.extraProperties,
    sequence = task.sequence,
    remoteHref = task.remoteHref,
    dtStamp = task.dtStamp,
    recurrenceId = task.recurrenceId.takeIf { it.isNotEmpty() },
    temporalMetadata = task.temporalMetadata,
    pendingAlarmRestore = task.pendingAlarmRestore,
)

fun ReminderEntity.toDomain(): TaskReminder = TaskReminder(
    id = id,
    offsetMinutes = offsetMinutes,
    relation = relation,
    action = action,
    triggerAt = triggerAt,
    description = description,
    repeatCount = repeatCount,
    snoozeDurationMinutes = snoozeDurationMinutes,
    offsetSeconds = offsetSeconds,
)

fun TodoTask.toEntity(): TaskEntity = TaskEntity(
    id = id,
    uid = uid,
    collectionId = collectionId,
    summary = summary,
    description = description,
    status = status,
    completedAt = completedAt,
    priority = priority,
    dtStart = dtStart,
    due = due,
    percentComplete = percentComplete,
    categories = categories,
    recurrenceRule = recurrenceRule,
    exDates = exDates,
    rDates = rDates,
    parentUid = parentUid,
    etag = etag,
    syncState = syncState,
    updatedAt = updatedAt,
    extraProperties = extraProperties,
    sequence = sequence,
    remoteHref = remoteHref,
    dtStamp = dtStamp,
    recurrenceId = recurrenceId.orEmpty(),
    temporalMetadata = temporalMetadata,
    pendingAlarmRestore = pendingAlarmRestore,
)

fun TaskReminder.toEntity(taskId: String): ReminderEntity = ReminderEntity(
    id = id,
    taskId = taskId,
    offsetMinutes = offsetMinutes,
    relation = relation,
    action = action,
    triggerAt = triggerAt,
    description = description,
    repeatCount = repeatCount,
    snoozeDurationMinutes = snoozeDurationMinutes,
    offsetSeconds = offsetSeconds,
)

fun CalDavDirectoryEntity.toDomain(): CalDavDirectory = CalDavDirectory(
    url = url,
    displayName = displayName,
    supportedComponents = supportedComponents,
    ctag = ctag,
    syncToken = syncToken,
    supportsVTodo = supportsVTodo,
)

fun CalDavDirectory.toEntity(): CalDavDirectoryEntity = CalDavDirectoryEntity(
    url = url,
    displayName = displayName,
    supportedComponents = supportedComponents,
    ctag = ctag,
    syncToken = syncToken,
    supportsVTodo = supportsVTodo,
)
