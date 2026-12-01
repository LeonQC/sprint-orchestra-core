# Who may use kubectl. A new cluster lets nobody in, not even the account admin: an IAM identity
# needs an access entry here. Without one, kubectl says "You must be logged in to the server".

locals {
  kubectl_users = {
    me            = var.admin_principal_arn
    github-infra  = var.github_infra_role_arn  # Helm in `up`, deletes the Ingress in `down`
    github-deploy = var.github_deploy_role_arn # kubectl apply on every deploy
  }
}

resource "aws_eks_access_entry" "kubectl" {
  for_each      = local.kubectl_users
  cluster_name  = aws_eks_cluster.main.name
  principal_arn = each.value
}

# Cluster admin for all three is fine for a one-person demo. A team would give github-deploy
# AmazonEKSEditPolicy scoped to the orchestra and monitoring namespaces.
resource "aws_eks_access_policy_association" "kubectl" {
  for_each      = local.kubectl_users
  cluster_name  = aws_eks_cluster.main.name
  principal_arn = each.value
  policy_arn    = "arn:aws:eks::aws:cluster-access-policy/AmazonEKSClusterAdminPolicy"

  access_scope {
    type = "cluster"
  }

  depends_on = [aws_eks_access_entry.kubectl]
}
