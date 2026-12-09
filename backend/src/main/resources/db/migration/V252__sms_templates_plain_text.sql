-- Text templates edited by hand carried emoji (a heart after the greeting): every emoji makes the whole text Unicode,
-- which is billed in 70 character parts instead of 160. After a sentence end the emoji just goes, after a word it leaves a full stop.
UPDATE sms_template_override SET body =
    regexp_replace(regexp_replace(regexp_replace(body, '[' || chr(65039) || chr(8205) || ']', '', 'g'), '([!.?]) ?[\U0001F000-\U0001FAFF☀-➿]+', '\1', 'g'),
                   ' ?[\U0001F000-\U0001FAFF☀-➿]+', '.', 'g')
WHERE body ~ '[\U0001F000-\U0001FAFF☀-➿]';
UPDATE sms_template_override SET body = replace(body, ' ' || chr(8212) || ' ', ', ') WHERE body LIKE '% ' || chr(8212) || ' %';
