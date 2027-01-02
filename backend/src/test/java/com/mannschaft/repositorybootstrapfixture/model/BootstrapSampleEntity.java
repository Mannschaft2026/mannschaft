package com.mannschaft.repositorybootstrapfixture.model;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;

/** 検体の Repository が扱う Entity。 */
@Entity
public class BootstrapSampleEntity {

    @Id
    private Long id;

    private String name;
}
