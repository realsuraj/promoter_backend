ALTER TABLE back_office_transfers DROP CONSTRAINT back_office_transfers_boxes_check;
ALTER TABLE back_office_transfers ADD CONSTRAINT back_office_transfers_boxes_check CHECK (boxes >= 0);
