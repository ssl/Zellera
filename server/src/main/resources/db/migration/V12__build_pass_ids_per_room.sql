ALTER TABLE `build_pass_furni`
  DROP KEY `uq_build_pass_furni_1`,
  ADD UNIQUE KEY `uq_build_pass_furni_1` (`room_id`, `client_id`);
