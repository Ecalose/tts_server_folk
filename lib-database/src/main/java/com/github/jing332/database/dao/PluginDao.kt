package com.github.jing332.database.dao

import android.database.SQLException
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.TypeConverters
import androidx.room.Update
import com.github.jing332.database.entities.MapConverters
import com.github.jing332.database.entities.plugin.Plugin
import com.github.jing332.database.entities.systts.AudioParams
import kotlinx.coroutines.flow.Flow

/** 列表查询专用：code 返回空字符串，避免大插件脚本撑爆 CursorWindow（约 1~2MB） */
private const val PLUGIN_LIGHT_COLUMNS =
    "id, isEnabled, version, name, pluginId, author, iconUrl, '' AS code, defVars, userVars, `order`, audioParams"

@Dao
@TypeConverters(MapConverters::class)
interface PluginDao {
    @get:Query("SELECT $PLUGIN_LIGHT_COLUMNS FROM plugin ORDER BY `order` ASC")
    val allWithoutCodeList: List<Plugin>

    @get:Query("SELECT $PLUGIN_LIGHT_COLUMNS FROM plugin WHERE isEnabled = '1' ORDER BY `order` ASC")
    val allEnabledWithoutCode: List<Plugin>

    @Query("SELECT $PLUGIN_LIGHT_COLUMNS FROM plugin ORDER BY `order` ASC")
    fun flowAllWithoutCode(): Flow<List<Plugin>>

    fun getAllWithoutCode(): List<Plugin> = allWithoutCodeList

    @get:Query("SELECT count(*) FROM plugin")
    val count: Int

    @Query("SELECT * FROM plugin WHERE id = :id")
    fun getById(id: Long): Plugin?

    @Query("SELECT code FROM plugin WHERE id = :id")
    fun getCode(id: Long): String?

    @Query("SELECT * FROM plugin WHERE pluginId = :pluginId")
    fun getByPluginId(pluginId: String): Plugin?

    @Query("SELECT * FROM plugin WHERE pluginId = :pluginId AND isEnabled")
    fun getEnabled(pluginId: String): Plugin?

    /**
     * 安全读取完整插件列表：逐个插件读取 code。
     * 某个插件脚本过大/损坏时只跳过该插件，不影响其余插件、界面和备份。
     */
    @Transaction
    fun getAllSafe(): List<Plugin> = loadSafely(allWithoutCodeList)

    @Transaction
    fun getAllEnabledSafe(): List<Plugin> = loadSafely(allEnabledWithoutCode)

    /** 读取单个完整插件，损坏时返回 null 由调用方决定如何处理 */
    fun getByIdSafe(id: Long): Plugin? = try {
        getById(id)
    } catch (_: SQLException) {
        null
    }

    fun loadSafely(plugins: List<Plugin>): List<Plugin> {
        val result = ArrayList<Plugin>(plugins.size)
        for (plugin in plugins) {
            try {
                result.add(plugin.copy(code = getCode(plugin.id).orEmpty()))
            } catch (_: SQLException) {
                // 单个插件 code 过大或损坏：跳过，避免整批 Cursor 填充失败
            }
        }
        return result
    }

    /** 以下更新只修改指定列，避免用不带 code 的轻量对象整行覆盖导致脚本被清空 */
    @Query("UPDATE plugin SET isEnabled = :enabled WHERE id = :id")
    fun updateEnabled(id: Long, enabled: Boolean)

    @Query("UPDATE plugin SET `order` = :order WHERE id = :id")
    fun updateOrder(id: Long, order: Int)

    @Query("UPDATE plugin SET userVars = :vars WHERE id = :id")
    fun updateUserVars(id: Long, vars: Map<String, String>)

    @Query("UPDATE plugin SET defVars = :vars WHERE id = :id")
    fun updateDefVars(id: Long, vars: Map<String, Map<String, String>>)

    @Query("UPDATE plugin SET audioParams = :params WHERE id = :id")
    fun updateAudioParams(id: Long, params: AudioParams)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(vararg data: Plugin)

    @Delete
    fun delete(vararg data: Plugin)

    @Update
    fun update(vararg data: Plugin)

    fun insertOrUpdate(vararg args: Plugin) {
        for (v in args) {
            val old = getByPluginId(v.pluginId)
            if (old == null) {
                insert(v)
                continue
            }

            if (v.pluginId == old.pluginId && v.version > old.version)
                update(v.copy(id = old.id))
        }
    }
}
