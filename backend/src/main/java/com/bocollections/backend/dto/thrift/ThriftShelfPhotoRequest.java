package com.bocollections.backend.dto.thrift;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

@Data
public class ThriftShelfPhotoRequest {

    @NotBlank
    private String imageBase64;

    private String imageMimeType = "image/jpeg";
}
