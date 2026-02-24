package picodb.index.simple

import picodb.Entity

/**
 * A specialized SortedIndex for String keys that provides efficient O(log N) prefix searches.
 */
class StringSortedIndex<ENTITY : Entity>(
    keyExtractor: (ENTITY) -> String?
) : SortedIndex<ENTITY, String>(keyExtractor) {

    fun findPrefix(prefix: String): Set<String> {
        val startKey = prefix
        val endKey = prefix + "\uFFFF"
        
        return index.subMap(startKey, true, endKey, true).values.flatten().toSet()
    }
}
