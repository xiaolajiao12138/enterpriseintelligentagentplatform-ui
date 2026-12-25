package com.shenzhenenergy.newplatform.persistence.files;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
/** 文件及目录的专用 SQL 接口；每个方法绑定固定实体表。 */
@Mapper
public interface FileMapper {
    /** 按主键读取，包括迁移和冲突检查所需墓碑。 */
    FileRow findFile(@Param("id") String id);
    /** 查询有效的明确实体。 */
    List<FileRow> listFiles();
    /** 创建结构化行，不覆盖现有主键。 */
    int insertFile(FileRow row);
    /** 以原版本条件更新，返回受影响行数。 */
    int updateFile(@Param("row") FileRow row,@Param("expectedVersion") long expectedVersion);
    /** 按主键读取，包括迁移和冲突检查所需墓碑。 */
    FileWriteJobRow findFileWriteJob(@Param("id") String id);
    /** 查询有效的明确实体。 */
    List<FileWriteJobRow> listFileWriteJobs();
    /** 创建结构化行，不覆盖现有主键。 */
    int insertFileWriteJob(FileWriteJobRow row);
    /** 以原版本条件更新，返回受影响行数。 */
    int updateFileWriteJob(@Param("row") FileWriteJobRow row,@Param("expectedVersion") long expectedVersion);
    /** 按主键读取，包括迁移和冲突检查所需墓碑。 */
    FileFolderRow findFileFolder(@Param("id") String id);
    /** 查询有效的明确实体。 */
    List<FileFolderRow> listFileFolders();
    /** 创建结构化行，不覆盖现有主键。 */
    int insertFileFolder(FileFolderRow row);
    /** 以原版本条件更新，返回受影响行数。 */
    int updateFileFolder(@Param("row") FileFolderRow row,@Param("expectedVersion") long expectedVersion);
    /** 按主键读取，包括迁移和冲突检查所需墓碑。 */
    PersonalEntryRow findPersonalEntry(@Param("id") String id);
    /** 查询有效的明确实体。 */
    List<PersonalEntryRow> listPersonalEntries();
    /** 创建结构化行，不覆盖现有主键。 */
    int insertPersonalEntry(PersonalEntryRow row);
    /** 以原版本条件更新，返回受影响行数。 */
    int updatePersonalEntry(@Param("row") PersonalEntryRow row,@Param("expectedVersion") long expectedVersion);
    // 专用业务查询在下方补充。
    /** 查询本人文件，SQL先限定所有者。 */
    List<FileRow> listFilesByOwner(@Param("ownerId") String ownerId);
    /** 查询某个虚拟目录及后代中有效的个人文件入口。 */
    List<FileRow> listFilesInFolderTree(@Param("ownerId") String ownerId,@Param("folderId") String folderId);
    /** 只恢复未成功的有效文件写任务。 */
    List<FileWriteJobRow> listUnfinishedFileWriteJobs();
    /** 查询本人虚拟目录树。 */
    List<FileFolderRow> listFileFoldersByOwner(@Param("ownerId") String ownerId);
    /** 根据所有者及精确相对路径定位目录。 */
    FileFolderRow findFileFolderByPath(@Param("ownerId") String ownerId,@Param("path") String path);
    /** 区分真实Run与诊断执行标识，不捏造外键。 */
    boolean hasRun(@Param("id") String id);
    /** 迁移历史目录时包含墓碑；同路径历史歧义交由迁移预检报告。 */
    FileFolderRow findAnyFileFolderByPath(@Param("ownerId") String ownerId,@Param("path") String path);
    /** 页面过滤只参与列表SQL，不改变文件生命周期或记忆向量处理。 */
    class CatalogQuery {
        public String ownerId;
        public String q;
        public String status;
        public String kind;
        public String tag;
        public String directoryPath;
        public com.shenzhenenergy.newplatform.core.PageRequest page;
    }
    /** 在数据库应用权限和筛选后读取页面记录。 */
    List<FileRow> queryFiles(CatalogQuery query);
    /** 与页面SQL共用过滤条件计数。 */
    long countFiles(CatalogQuery query);
}
