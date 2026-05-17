#ifndef SQLITESTORAGE_H
#define SQLITESTORAGE_H

#include <condition_variable>
#include <cstdint>
#include <deque>
#include <functional>
#include <memory>
#include <mutex>
#include <sqlite3.h>
#include <string>
#include <string_view>
#include <thread>
#include <vector>

class SqliteStorage
{
public:
    struct StoredRecord
    {
        std::string document;
        std::int64_t timestamp = 0;
        std::string data;
    };

    struct StoredKeyValue
    {
        std::string key;
        std::string value;
    };

    struct ApiKeyRow
    {
        std::string key;
        std::string scope;
        bool deletable = false;
    };

    SqliteStorage() = default;
    ~SqliteStorage();

    bool initialize(std::string_view dataFolder);
    void shutdown();
    bool isOpen() const;

    std::vector<std::string> collections() const;
    std::vector<StoredRecord> fetchRecords(std::string_view collection) const;
    std::vector<StoredKeyValue> fetchKeyValues(std::string_view collection) const;

    bool upsertRecord(std::string_view collection, std::string_view document, std::int64_t timestamp, std::string_view data);
    bool deleteRecord(std::string_view collection, std::string_view document, std::int64_t timestamp);
    bool deleteRecordsInRange(std::string_view collection, std::string_view document, std::int64_t fromTs, std::int64_t toTs);
    bool deleteDocument(std::string_view collection, std::string_view document);
    bool deleteCollection(std::string_view collection);
    bool upsertKeyValue(std::string_view collection, std::string_view key, std::string_view value);
    bool removeKeyValue(std::string_view collection, std::string_view key);

    bool upsertApiKey(std::string_view key, std::string_view scope, bool deletable);
    bool deleteApiKey(std::string_view key);
    std::vector<ApiKeyRow> fetchApiKeys() const;
    bool beginTransaction();
    bool commitTransaction();
    void rollbackTransaction();
    bool checkpointWal(bool truncate);

private:
    struct WriteJob;

    bool ensureSchema();
    bool exec(std::string_view sql) const;
    bool enqueueWrite(std::function<bool()> operation, bool waitForCompletion);
    void startWriteThread();
    void stopWriteThread();
    void writeLoop();
    void logError(std::string_view context) const;

    bool upsertRecordNow(std::string_view collection, std::string_view document, std::int64_t timestamp, std::string_view data);
    bool deleteRecordNow(std::string_view collection, std::string_view document, std::int64_t timestamp);
    bool deleteRecordsInRangeNow(std::string_view collection, std::string_view document, std::int64_t fromTs, std::int64_t toTs);
    bool deleteDocumentNow(std::string_view collection, std::string_view document);
    bool deleteCollectionNow(std::string_view collection);
    bool upsertKeyValueNow(std::string_view collection, std::string_view key, std::string_view value);
    bool removeKeyValueNow(std::string_view collection, std::string_view key);
    bool upsertApiKeyNow(std::string_view key, std::string_view scope, bool deletable);
    bool deleteApiKeyNow(std::string_view key);
    bool execNow(std::string_view sql) const;
    bool checkpointWalNow(bool truncate);

    static void bindText(sqlite3_stmt* stmt, int index, std::string_view value);
    static std::string columnText(sqlite3_stmt* stmt, int index);

    sqlite3* m_db = nullptr;
    std::string m_dbFilePath;
    std::thread m_writeThread;
    std::deque<std::shared_ptr<WriteJob>> m_writeQueue;
    std::mutex m_writeMutex;
    std::condition_variable m_writeCv;
    bool m_writeStopping = false;
    bool m_acceptingWrites = false;
};

#endif // SQLITESTORAGE_H
