package io.github.sahilmakkar.chronos.storage

import io.github.sahilmakkar.chronos.port.TaskStore
import io.github.sahilmakkar.chronos.storage.mapper.toTaskInfo
import io.github.sahilmakkar.chronos.task.model.TaskInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Production implementation of [TaskStore] providing reactive data observation flows and one-shot queries backed by [TaskDao].
 */
internal class RoomTaskStore(
    private val dao: TaskDao
) : TaskStore {

    override fun observeTask(id: String): Flow<TaskInfo?> =
        dao.observeTask(id = id).map { entity ->
            entity?.let {
                val tags = dao.getTagsForTask(taskId = it.id).toSet()
                it.toTaskInfo(tags = tags)
            }
        }

    override fun observeTasksByTag(tag: String): Flow<List<TaskInfo>> =
        dao.observeTasksByTag(tag = tag).map { list -> mapWithTags(list) }

    override fun observeTasksByName(name: String): Flow<List<TaskInfo>> =
        dao.observeTasksByName(name = name).map { list -> mapWithTags(list) }

    override suspend fun getTask(id: String): TaskInfo? {
        val entity = dao.getTask(id = id) ?: return null
        val tags = dao.getTagsForTask(taskId = entity.id).toSet()
        return entity.toTaskInfo(tags = tags)
    }

    override suspend fun getTasksByTag(tag: String): List<TaskInfo> =
        mapWithTags(dao.getTasksByTag(tag = tag))

    override suspend fun getTasksByName(name: String): List<TaskInfo> =
        mapWithTags(dao.getTasksByName(name = name))

    override suspend fun pruneFinishedTasks(): Int = dao.deleteFinishedTasks()

    private suspend fun mapWithTags(entities: List<TaskEntity>): List<TaskInfo> {
        if (entities.isEmpty()) return emptyList()
        val tagsByTaskId =
            dao.getTagsForTasks(taskIds = entities.map { it.id })
                .groupBy(keySelector = { it.taskId }, valueTransform = { it.tag })
        return entities.map { entity ->
            entity.toTaskInfo(tags = tagsByTaskId[entity.id]?.toSet() ?: emptySet())
        }
    }
}
