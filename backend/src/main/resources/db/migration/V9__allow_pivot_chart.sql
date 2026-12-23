ALTER TABLE chart DROP CONSTRAINT ck_chart_type;
ALTER TABLE chart ADD CONSTRAINT ck_chart_type
    CHECK (chart_type IN ('TABLE', 'BAR', 'LINE', 'KPI', 'PIE', 'PIVOT'));
