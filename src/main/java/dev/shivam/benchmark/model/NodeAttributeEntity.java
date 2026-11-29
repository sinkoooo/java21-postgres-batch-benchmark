package dev.shivam.benchmark.model;

import jakarta.persistence.*;

@Entity
@Table(name = "node_attribute")
public class NodeAttributeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "node_id", nullable = false)
    private ResourceNodeEntity node;

    @Column(name = "attr_key", nullable = false, length = 64)
    private String attrKey;

    @Column(name = "attr_value", nullable = false, length = 256)
    private String attrValue;

    public NodeAttributeEntity() {
    }

    public NodeAttributeEntity(ResourceNodeEntity node, String attrKey, String attrValue) {
        this.node = node;
        this.attrKey = attrKey;
        this.attrValue = attrValue;
    }

    public Long getId() {
        return id;
    }

    public ResourceNodeEntity getNode() {
        return node;
    }

    public String getAttrKey() {
        return attrKey;
    }

    public String getAttrValue() {
        return attrValue;
    }
}
