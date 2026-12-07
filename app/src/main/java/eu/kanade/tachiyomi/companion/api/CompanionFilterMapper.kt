package eu.kanade.tachiyomi.companion.api

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList

internal object CompanionFilterMapper {

    fun toDtoList(filterList: FilterList): List<FilterDto> {
        return filterList.mapIndexed { index, filter ->
            toDto(index, filter)
        }
    }

    private fun toDto(index: Int, filter: Filter<*>): FilterDto {
        return when (filter) {
            is Filter.Header -> FilterDto(
                index = index,
                type = "header",
                name = filter.name,
            )
            is Filter.Separator -> FilterDto(
                index = index,
                type = "separator",
                name = filter.name,
            )
            is Filter.Text -> FilterDto(
                index = index,
                type = "text",
                name = filter.name,
                textValue = filter.state,
            )
            is Filter.CheckBox -> FilterDto(
                index = index,
                type = "checkbox",
                name = filter.name,
                boolValue = filter.state,
            )
            is Filter.TriState -> FilterDto(
                index = index,
                type = "tristate",
                name = filter.name,
                intValue = filter.state,
            )
            is Filter.Select<*> -> FilterDto(
                index = index,
                type = "select",
                name = filter.name,
                values = filter.values.map { it.toString() },
                intValue = filter.state,
            )
            is Filter.Sort -> FilterDto(
                index = index,
                type = "sort",
                name = filter.name,
                values = filter.values.toList(),
                sortSelection = filter.state?.let {
                    SortSelectionDto(index = it.index, ascending = it.ascending)
                },
            )
            is Filter.Group<*> -> FilterDto(
                index = index,
                type = "group",
                name = filter.name,
                children = filter.state.mapIndexedNotNull { childIndex, item ->
                    (item as? Filter<*>)?.let { toDto(childIndex, it) }
                },
            )
        }
    }

    fun applyInputs(filterList: FilterList, inputs: List<FilterInputDto>): FilterList {
        if (inputs.isEmpty()) return filterList
        applyToList(filterList.list, inputs)
        return filterList
    }

    private fun applyToList(filters: List<Filter<*>>, inputs: List<FilterInputDto>) {
        inputs.forEach { input ->
            val target = filters.getOrNull(input.index) ?: return@forEach
            when (target) {
                is Filter.Text -> input.textValue?.let { target.state = it }
                is Filter.CheckBox -> input.boolValue?.let { target.state = it }
                is Filter.TriState -> input.intValue?.let {
                    if (it in Filter.TriState.STATE_IGNORE..Filter.TriState.STATE_EXCLUDE) {
                        target.state = it
                    }
                }
                is Filter.Select<*> -> input.intValue?.let {
                    if (it in target.values.indices) {
                        target.state = it
                    }
                }
                is Filter.Sort -> input.sortSelection?.let { sel ->
                    if (sel.index in target.values.indices) {
                        target.state = Filter.Sort.Selection(sel.index, sel.ascending)
                    }
                }
                is Filter.Group<*> -> {
                    val children = target.state.mapNotNull { it as? Filter<*> }
                    applyToList(children, input.children)
                }
                is Filter.Header, is Filter.Separator -> Unit
            }
        }
    }
}
