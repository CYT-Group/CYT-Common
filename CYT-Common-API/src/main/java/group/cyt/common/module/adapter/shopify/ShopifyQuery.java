package group.cyt.common.module.adapter.shopify;

/** Vendor documents owned by the Java adapter; referenced through enum constants. */
enum ShopifyQuery {
  ORDER(
"""

query Order($id: ID!, $withCheckout: Boolean! = false, $withInvoice: Boolean! = false, $withInvoiceZone: Boolean! = false, $withOrigin: Boolean! = false, $withLocationDetails: Boolean! = true, $withArn: Boolean! = true, $withNotice: Boolean! = false, $withTax: Boolean! = false, $withBilling: Boolean! = false) {
  shop @include(if: $withInvoiceZone) { ianaTimezone }
  order(id: $id) {
    id name confirmationNumber createdAt updatedAt note tags email
    displayFinancialStatus displayFulfillmentStatus cancelReason cancelledAt
    discountCodes taxesIncluded
    totalWeight @include(if: $withInvoice)
    fulfillmentsCount @include(if: $withInvoice) { count precision }
    shippingLines(first: 30) @include(if: $withCheckout) {
      nodes { title code } pageInfo { hasNextPage }
    }
    discountApplications(first: 50) @include(if: $withCheckout) {
      nodes {
        ... on DiscountCodeApplication { code }
        ... on AutomaticDiscountApplication { title }
        ... on ManualDiscountApplication { title }
        ... on ScriptDiscountApplication { title }
      }
      pageInfo { hasNextPage }
    }
    statusPageUrl @include(if: $withNotice)
    subtotalPriceSet { presentmentMoney { amount currencyCode } }
    totalTipReceivedSet { presentmentMoney { amount currencyCode } }
    totalPriceSet { shopMoney { amount currencyCode } presentmentMoney { amount currencyCode } }
    totalDiscountsSet { shopMoney { amount currencyCode } presentmentMoney { amount currencyCode } }
    totalTaxSet { shopMoney { amount currencyCode } presentmentMoney { amount currencyCode } }
    totalShippingPriceSet { shopMoney { amount currencyCode } presentmentMoney { amount currencyCode } }
    totalReceivedSet { presentmentMoney { amount currencyCode } }
    totalRefundedSet { shopMoney { amount currencyCode } presentmentMoney { amount currencyCode } }
    customer { id displayName email }
    fulfillments(first: 10) {
      id status displayStatus estimatedDeliveryAt trackingInfo { number company url }
      deliveredAt @include(if: $withInvoice)
      invoiceItems: fulfillmentLineItems(first: 50) @include(if: $withInvoice) {
        nodes { quantity lineItem { id requiresShipping } } pageInfo { hasNextPage }
      }
      location @include(if: $withOrigin) {
        id
        name @include(if: $withLocationDetails)
        address @include(if: $withLocationDetails) { countryCode }
      }
      fulfillmentLineItems(first: 30) @include(if: $withOrigin) {
        nodes { quantity lineItem { id sku } } pageInfo { hasNextPage }
      }
      shipmentItems: fulfillmentLineItems(first: 50) @include(if: $withNotice) {
        nodes { quantity lineItem { id title variant { title } image { url } } } pageInfo { hasNextPage }
      }
    }
    shippingAddress {
      name address1 address2 city province zip countryCodeV2 phone
      company @include(if: $withInvoice) country @include(if: $withInvoice)
    }
    localizationExtensions(first: 10, purposes: [TAX, SHIPPING]) @include(if: $withTax) { nodes { key value } }
    billingAddress @include(if: $withBilling) { name company address1 address2 city province zip countryCodeV2 country phone }
    lineItems(first: 50) { edges { node {
      requiresShipping @include(if: $withInvoice)
      customAttributes @include(if: $withCheckout) { key value }
      id title quantity sku image @include(if: $withNotice) { url }
      originalUnitPriceSet { shopMoney { amount currencyCode } presentmentMoney { amount currencyCode } }
      discountAllocations { allocatedAmountSet { shopMoney { amount currencyCode } presentmentMoney { amount currencyCode } } }
      variant { title }
    } } pageInfo { hasNextPage hasPreviousPage endCursor } }
    transactionsCount { count precision }
    transactions(first: 250) {
      id kind status gateway formattedGateway createdAt processedAt paymentId
      parentTransaction { id }
      paymentDetails { ... on CardPaymentDetails { company number wallet paymentMethodName } }
      shopifyPaymentsSet @include(if: $withArn) { refundSet { acquirerReferenceNumber } }
      amountSet { shopMoney { amount currencyCode } presentmentMoney { amount currencyCode } }
    }
    refunds {
      id createdAt
      transactions(first: 20) { nodes { id } pageInfo { hasNextPage } }
    }
  }
}
"""),
  ORDER_CONFIRMATIONS(
"""
query OrderConfirmations($first: Int!, $query: String, $after: String, $sortKey: OrderSortKeys, $reverse: Boolean) {
  orders(first: $first, query: $query, after: $after, sortKey: $sortKey, reverse: $reverse) {
    edges { node { id confirmationNumber } }
    pageInfo { hasNextPage endCursor }
  }
}
"""),
  ORDER_CARD_LAST4(
"""
query OrderCardLast4($first: Int!, $query: String, $after: String, $sortKey: OrderSortKeys, $reverse: Boolean) {
  orders(first: $first, query: $query, after: $after, sortKey: $sortKey, reverse: $reverse) {
    edges { node { id transactions(first: 20) { id paymentDetails { ... on CardPaymentDetails { number } } } } }
    pageInfo { hasNextPage endCursor }
  }
}
"""),
  ORDERS(
"""

query Orders($first: Int!, $query: String, $after: String, $sortKey: OrderSortKeys, $reverse: Boolean, $withCardLast4: Boolean! = false, $withDelivery: Boolean! = true) {
  orders(first: $first, query: $query, after: $after, sortKey: $sortKey, reverse: $reverse) {
    edges { node {
      id name confirmationNumber createdAt updatedAt note tags email
      displayFinancialStatus displayFulfillmentStatus
      cancelReason cancelledAt closedAt returnStatus discountCodes taxesIncluded
      disputes { status initiatedAs }
      shippingLine { title code deliveryCategory }
      fulfillmentOrders(first: 5) @include(if: $withDelivery) {
        nodes { deliveryMethod { methodType } fulfillmentHolds { reason } }
      }
      totalDiscountsSet { shopMoney { amount currencyCode } }
      totalTaxSet { shopMoney { amount currencyCode } }
      totalPriceSet { shopMoney { amount currencyCode } }
      totalShippingPriceSet { shopMoney { amount currencyCode } }
      totalRefundedSet { shopMoney { amount currencyCode } }
      customer { id displayName email }
      fulfillments(first: 10) { id status displayStatus trackingInfo { number company url } }
      shippingAddress { name address1 address2 city province zip countryCodeV2 phone }
      lineItems(first: 50) { edges { node {
        id title quantity sku
        originalUnitPriceSet { shopMoney { amount currencyCode } }
        discountAllocations { allocatedAmountSet { shopMoney { amount currencyCode } } }
        variant { title }
      } } pageInfo { hasNextPage hasPreviousPage endCursor } }
      transactions(first: 20) { id kind status gateway processedAt paymentId
        paymentDetails @include(if: $withCardLast4) { ... on CardPaymentDetails { number } }
        amountSet { shopMoney { amount currencyCode } } }
    } }
    pageInfo { hasNextPage endCursor }
  }
}
"""),
  ORDER_CANCEL_STATE(
"""
query OrderCancelState($id: ID!) {
  shop { myshopifyDomain }
  order(id: $id) {
    id updatedAt cancelledAt displayFulfillmentStatus displayFinancialStatus
    customer { id }
    fulfillments(first: 10) { status }
    totalReceivedSet { presentmentMoney { amount currencyCode } }
    totalRefundedSet { presentmentMoney { amount currencyCode } }
  }
}
"""),
  ORDER_CANCEL(
"""
mutation OrderCancel($orderId: ID!, $reason: OrderCancelReason!,
    $refundMethod: OrderCancelRefundMethodInput!, $restock: Boolean!, $notifyCustomer: Boolean!,
    $staffNote: String) {
  orderCancel(orderId: $orderId, reason: $reason, refundMethod: $refundMethod,
      restock: $restock, notifyCustomer: $notifyCustomer, staffNote: $staffNote) {
    job { id done }
    orderCancelUserErrors { code message field }
    userErrors { message field }
  }
}
"""),
  ORDER_LINES(
"""
query OrderLines($id: ID!, $after: String!) {
  order(id: $id) {
    id updatedAt
    lineItems(first: 50, after: $after) {
      edges { node { id title quantity sku
        originalUnitPriceSet { shopMoney { amount currencyCode } presentmentMoney { amount currencyCode } }
        discountAllocations { allocatedAmountSet { shopMoney { amount currencyCode } presentmentMoney { amount currencyCode } } }
        variant { title }
      } }
      pageInfo { hasNextPage hasPreviousPage endCursor }
    }
  }
}
"""),
  PRODUCTS(
"""

query Products($first: Int!, $query: String, $after: String, $sortKey: ProductSortKeys, $reverse: Boolean!) {
  products(first: $first, query: $query, after: $after, sortKey: $sortKey, reverse: $reverse) {
    edges { node { id title handle status totalInventory updatedAt
      variantsCount { count }
      variants(first: 10) { edges { node { id sku } } } } }
    pageInfo { hasNextPage endCursor }
  }
}
"""),
  PRODUCT(
"""

query Product($id: ID!) {
  product(id: $id) {
    id title handle status descriptionHtml totalInventory updatedAt
    variants(first: 50) { edges { node { id sku price inventoryQuantity } } }
  }
}
"""),
  ORDER_TAGS_DELTA("""
      mutation ChangeOrderTags($id: ID!, $add: [String!]!, $remove: [String!]!,
                               $adding: Boolean!, $removing: Boolean!) {
        tagsRemove(id: $id, tags: $remove) @include(if: $removing) {
          node { ... on Order { id tags updatedAt } } userErrors { field message }
        }
        tagsAdd(id: $id, tags: $add) @include(if: $adding) {
          node { ... on Order { id tags updatedAt } } userErrors { field message }
        }
      }
      """),
  ORDER_UPDATE(
"""

mutation OrderUpdate($input: OrderInput!) {
  orderUpdate(input: $input) {
    order { id name note tags email updatedAt
      shippingAddress { name address1 address2 city province zip countryCodeV2 phone } }
    userErrors { field message }
  }
}
"""),
  REFUND_PREFLIGHT(
"""

query RefundPreflight($id: ID!) {
  order(id: $id) {
    id name displayFinancialStatus
    totalPriceSet { shopMoney { amount currencyCode } }
    totalRefundedSet { shopMoney { amount currencyCode } }
    lineItems(first: 100) { edges { node {
      id quantity currentQuantity
      originalUnitPriceSet { shopMoney { amount currencyCode } }
    } } }
    transactions(first: 20) { id kind status gateway processedAt
      amountSet { shopMoney { amount currencyCode } } }
  }
}
"""),
  REFUND_CREATE(
"""

mutation RefundCreate($input: RefundInput!) {
  refundCreate(input: $input) @idempotent(key: "__KEY__") {
    refund { id createdAt note
      totalRefundedSet { shopMoney { amount currencyCode } } }
    order { id name displayFinancialStatus
      totalRefundedSet { shopMoney { amount currencyCode } } }
    userErrors { field message }
  }
}
"""),
  REFUNDS(
"""

query RefundOrders($first: Int!, $query: String, $after: String, $complete: Boolean! = false,
    $refundLimit: Int = 20) {
  orders(first: $first, query: $query, after: $after, sortKey: UPDATED_AT, reverse: false) {
    edges { node {
      id name createdAt updatedAt displayFinancialStatus
      customer { email displayName }
      totalRefundedSet { shopMoney { amount currencyCode } }
      refunds(first: $refundLimit) {
        id createdAt note
        totalRefundedSet { shopMoney { amount currencyCode } }
        refundLineItems(first: 50) { edges { node {
          quantity
          lineItem { sku title }
          subtotalSet { shopMoney { amount currencyCode } }
        } } }
        transactions(first: 10) {
          edges { node {
            id kind status gateway processedAt
            amountSet {
              shopMoney { amount currencyCode }
              presentmentMoney @include(if: $complete) { amount currencyCode }
            }
          } }
          pageInfo @include(if: $complete) { hasNextPage endCursor }
        }
      }
    } }
    pageInfo { hasNextPage endCursor }
  }
}
"""),
  ORDER_REFUND_TOTALS(
"""
query OrderRefundTotals($ids: [ID!]!) {
  nodes(ids: $ids) {
    ... on Order {
      id updatedAt
      totalRefundedSet { shopMoney { amount currencyCode } }
      refunds {
        id
        transactions(first: 5) {
          edges { node { id kind status amountSet { shopMoney { amount currencyCode } } } }
          pageInfo { hasNextPage endCursor }
        }
      }
    }
  }
}
"""),
  REFUND_TRANSACTIONS(
"""
query RefundTransactions($id: ID!, $after: String!) {
  node(id: $id) {
    ... on Refund {
      id
      transactions(first: 50, after: $after) {
        edges { node {
          id kind status gateway processedAt
          amountSet { shopMoney { amount currencyCode } presentmentMoney { amount currencyCode } }
        } }
        pageInfo { hasNextPage endCursor }
      }
    }
  }
}
"""),
  RETURNS(
"""

query ReturnOrders($first: Int!, $query: String, $after: String) {
  orders(first: $first, query: $query, after: $after, sortKey: UPDATED_AT, reverse: false) {
    edges { node {
      id name createdAt updatedAt displayFinancialStatus
      customer { email displayName }
      returns(first: 3) {
        edges { node {
          id name status createdAt totalQuantity
          returnLineItems(first: 10) { edges { node {
            quantity returnReasonNote
            returnReasonDefinition { handle name }
          } } }
          reverseFulfillmentOrders(first: 1) { edges { node {
            lineItems(first: 10) { edges { node {
              totalQuantity
              fulfillmentLineItem { lineItem { sku title } }
            } } }
          } } }
        } }
      }
    } }
    pageInfo { hasNextPage endCursor }
  }
}
"""),
  INVENTORY(
"""

mutation SetInventory($input: InventorySetQuantitiesInput!) {
  inventorySetQuantities(input: $input) {
    userErrors { field message }
  }
}
"""),
  VARIANT_SKU(
"""
query ReshipVariant($query: String!) {
  productVariants(first: 10, query: $query) { nodes { id sku title } }
}"""),
  ORDER_CREATE(
"""
mutation ReshipCreate($order: OrderCreateOrderInput!, $options: OrderCreateOptionsInput) {
  orderCreate(order: $order, options: $options) {
    order { id name } userErrors { field message }
  }
}""");

  private final String document;

  ShopifyQuery(String document) {
    this.document = document;
  }

  String document() {
    return document;
  }
}
