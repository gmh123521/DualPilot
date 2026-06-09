package cn.mahir.dual.pilot.document.entity;

import org.springframework.web.multipart.MultipartFile;

/**
 * @author Mahir
 * @param file
 * @param uploadUser
 * @param title
 * @param accessibleBy
 * @param description
 * @param knowledgeBaseType
 */
public record DocumentUploadParam(MultipartFile file, String uploadUser, String title, String accessibleBy,
                                  String description, String knowledgeBaseType,String tableName) {
}
