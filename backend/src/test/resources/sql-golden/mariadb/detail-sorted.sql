SELECT `region_code`, `manager`, `opened_on` FROM `sample`.`regions` ORDER BY `manager` IS NULL, `manager` ASC, `opened_on` IS NULL, `opened_on` DESC LIMIT 501
