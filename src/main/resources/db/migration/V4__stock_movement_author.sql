-- Quién hizo cada movimiento de stock (nombre o correo del token)
ALTER TABLE resource_stock_movements ADD COLUMN performed_by VARCHAR(255);
