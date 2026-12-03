class CompiledInPredicate extends CompiledPredicate {

    constructor(columnIndex,
                values) {

        super(columnIndex);

        this.values =
            Array.isArray(values)
                ? values
                : (values === undefined || values === null ? [] : [values]);

        // Compare as text, like EQUALS: a value sent as "25" or 25 matches a cell holding 25 or "25".
        // Strict Set/includes equality (SameValueZero) never matched a number cell against a text value,
        // so e.g. a digits-only id that Sheets stored as a number was never found. Converted once, O(1) lookup.
        this.valueTexts =
            new Set(this.values.map(value => String(value)));

    }

    matches(row) {

        return this.valueTexts.has(
            String(row.values[this.columnIndex])
        );

    }

}