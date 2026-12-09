package com.app.eventmanagmentsystem.repository;

import com.app.eventmanagmentsystem.model.WhatsAppTemplateConfig;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface WhatsAppTemplateConfigRepository extends JpaRepository<WhatsAppTemplateConfig, UUID> {

    Optional<WhatsAppTemplateConfig> findByTemplateKey(String templateKey);

    Optional<WhatsAppTemplateConfig> findByTemplateNameIgnoreCaseAndLanguageIgnoreCase(String templateName, String language);

    Optional<WhatsAppTemplateConfig> findFirstByTemplateNameIgnoreCase(String templateName);

    List<WhatsAppTemplateConfig> findAllByOrderByTemplateKeyAsc();
}
